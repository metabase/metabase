(ns metabase.server.middleware.log
  "Ring middleware for logging API requests/responses."
  (:require
   [clojure.core.async :as a]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api-keys.usage :as api-keys.usage]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.driver.sql-jdbc.execute.diagnostic :as sql-jdbc.execute.diagnostic]
   [metabase.request.core :as request]
   [metabase.server.instance :as server]
   [metabase.server.settings :as server.settings]
   [metabase.server.streaming-response :as streaming-response]
   [metabase.server.streaming-response.thread-pool :as thread-pool]
   [metabase.util :as u]
   [metabase.util.async :as async.u]
   [metabase.util.log :as log]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline])
  (:import
   (clojure.core.async.impl.channels ManyToManyChannel)
   (com.mchange.v2.c3p0 PoolBackedDataSource)
   (metabase.server.streaming_response StreamingResponse)
   (org.apache.logging.log4j ThreadContext)
   (org.eclipse.jetty.util.thread QueuedThreadPool)))

(set! *warn-on-reflection* true)

;; To simplify passing large amounts of arguments around, the logging functions below take an "info" map that
;; looks like
;;
;;     {:request ..., :response ..., :start-time ..., :call-count-fn ..., :diag-info-fn ..., :log-context ...}
;;
;; This map is built in `log-api-call` at the bottom of this namespace, once a response exists. API-key usage
;; recording is a separate concern with its own inputs — see [[record-api-key-usage!]] — and never touches it.

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                   Getting & Formatting Request/Response Info                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

;; These functions take parts of the info map and convert it into formatted strings.

(defn- format-status-info
  [{:keys [async-status]
    {:keys [request-method uri] :or {request-method :XXX}} :request
    {:keys [status]} :response}]
  (str
   (format "%s %s %d" (u/upper-case-en (name request-method)) uri status)
   (when async-status
     (format " [ASYNC: %s]" async-status))))

(defn- format-performance-info
  [{:keys [start-time call-count-fn _diag-info-fn]
    :or {start-time    (u/start-timer)
         call-count-fn (constantly -1)}}]
  (let [elapsed-time (u/since-ms start-time)
        db-calls     (call-count-fn)]
    (format "%.0fms (%s DB calls)" elapsed-time db-calls)))

(defn- stats [diag-info-fn]
  (str
   (when-let [^PoolBackedDataSource pool (let [data-source (mdb/data-source)]
                                           (when (instance? PoolBackedDataSource data-source)
                                             data-source))]
     (format "App DB connections: %s/%s"
             (.getNumBusyConnectionsAllUsers pool) (.getNumConnectionsAllUsers pool)))
   " "
   (when-let [^QueuedThreadPool pool (some-> (server/instance) .getThreadPool)]
     (format "Jetty threads: %s/%s (%s idle, %s queued)"
             (.getBusyThreads pool)
             (.getMaxThreads pool)
             (.getIdleThreads pool)
             (.getQueueSize pool)))
   " "
   (format "(%s total active threads)" (Thread/activeCount))
   " "
   (format "Queries in flight: %s" (thread-pool/active-thread-count))
   " "
   (format "(%s queued)" (thread-pool/queued-thread-count))
   (when diag-info-fn
     (when-let [diag-info (not-empty (diag-info-fn))]
       (format
        "; %s DB %s connections: %d/%d (%d threads blocked)"
        (some-> diag-info ::sql-jdbc.execute.diagnostic/driver name)
        (::sql-jdbc.execute.diagnostic/database-id diag-info)
        (::sql-jdbc.execute.diagnostic/active-connections diag-info)
        (::sql-jdbc.execute.diagnostic/total-connections diag-info)
        (::sql-jdbc.execute.diagnostic/threads-waiting diag-info))))))

(defn- format-threads-info [{:keys [diag-info-fn]} {:keys [include-stats?]}]
  (when include-stats?
    (stats diag-info-fn)))

(defn- format-log-context [{:keys [log-context]} _]
  (pr-str log-context))

(defn- format-info [info opts]
  (str/join " " (filter some? [(format-status-info info)
                               (format-performance-info info)
                               (format-threads-info info opts)
                               (format-log-context info opts)])))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Logging the Info                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

;; `log-info` below takes an info map and actually writes the log message, using the format functions from the section
;; above to create the combined message.

;; `log-options` determines some other formatting options, such as the color of the message. The first logger out of the
;; list below whose `:status-pred` is true will be used to log the API request/response.
;;
;; `include-stats?` here is to avoid incurring the cost of collecting the Jetty stats and concatenating the extra
;; strings when they're just going to be ignored. This is automatically handled by the macro, but is bypassed once we
;; wrap it in a function
(def ^:private log-options
  [{:status-pred    #(>= % 500)
    :error?         true
    :color          'red
    :log-fn         #(log/error %)
    :include-stats? false}
   {:status-pred    #(>= % 403)
    :error?         true
    :color          'red
    :log-fn         #(log/warn  %)
    :include-stats? false}
   {:status-pred    #(>= % 400)
    :error?         true
    :color          'red
    :log-fn         #(log/debug %)
    :include-stats? false}
   {:status-pred    (constantly true)
    :error?         false
    :color          'green
    :log-fn         #(log/debug %)
    :include-stats? true}])

(defn- route-label
  "A bounded label for the route of `request`: the method and the route template routing matched, such as
  `GET /api/card/:id`. A request that no `defendpoint` handled has no template, and gets its first four path segments
  with IDs, UUIDs and tokens replaced by `:id` instead, such as `GET /api/embed/dashboard/:id`."
  [{:keys [request-method ^String uri], :as request}]
  (str (u/upper-case-en (name (or request-method :unknown)))
       " "
       (or (some-> (get request api.macros/route-template-carrier-key) deref)
           (let [segments (->> (str/split (or uri "") #"/")
                               (remove str/blank?)
                               (take 4)
                               (map #(if (re-matches #"\d+|[0-9a-fA-F-]{32,36}|[^.]+\.[^.]+\.[^.]+" %) ":id" %)))]
             (str "/" (str/join "/" segments))))))

(defn- record-app-db-statements!
  "Record how many app DB statements the request made, by route. 404s are skipped so that requests to made-up paths
  can't add label values."
  [{:keys [request response call-count-fn]}]
  (when (and call-count-fn (not= 404 (:status response)))
    (try
      (analytics/observe! :metabase-api/app-db-statements {:route (route-label request)} (call-count-fn))
      (catch Throwable e
        (log/debugf "Error recording app DB statements for API request: %s" (ex-message e))))))

(defn- parse-call-site-threshold
  "The call-site threshold from the value of `MB_APP_DB_CALL_SITE_THRESHOLD`, or `default` when it is unset or not a
  whole number."
  [s default]
  (if (str/blank? s)
    default
    (or (parse-long (str/trim s))
        (do (log/warnf "Ignoring MB_APP_DB_CALL_SITE_THRESHOLD %s: not a whole number. Using %d." (pr-str s) default)
            default))))

(def ^:private call-site-threshold
  "Past this many app DB statements, a request records where each further statement comes from, and the top call
  sites are logged just before its log line. A request that makes this many statements is almost always repeating one
  lookup. `MB_APP_DB_CALL_SITE_THRESHOLD` lowers it to investigate a smaller repeat on one instance."
  (parse-call-site-threshold (config/config-str :mb-app-db-call-site-threshold) 200))

(def ^:private skipped-frame-prefixes
  "Frames that are the machinery of running a statement rather than the code asking for it."
  ["metabase.app_db." "metabase.util." "metabase.util$" "metabase.models.interface$" "metabase.server.middleware.log$"
   "metabase.premium_features.defenterprise$" "metabase.driver.sql_jdbc.execute.diagnostic$"])

(defn- frame-fn-name
  "`metabase.foo.bar$baz` for a stack frame: its class without the compiler's suffixes, such as `fn__123`, and the
  wrapper that `mu/defn` adds."
  [^StackTraceElement frame]
  (-> (.getClassName frame)
      (str/replace #"\$(fn|eval|mufn)__\d+|\$mufn|_AMPERSAND_|__\d+" "")))

(defn- app-db-call-site
  "The first two Metabase functions on the current stack outside the statement machinery: the lookup and its caller,
  as `metabase.foo.db$lookup:12 <- metabase.foo.core$caller:34`."
  []
  (->> (.getStackTrace (Thread/currentThread))
       (filter (fn [^StackTraceElement frame]
                 (let [cls (.getClassName frame)]
                   (and (or (str/starts-with? cls "metabase.") (str/starts-with? cls "metabase_enterprise."))
                        (not-any? #(str/starts-with? cls %) skipped-frame-prefixes)))))
       ;; a class without `$fn` is a namespace-level wrapper, such as the outer function `mu/defn` generates
       (filter #(str/includes? (frame-fn-name %) "$"))
       (partition-by frame-fn-name)
       (take 2)
       (map (fn [[^StackTraceElement frame]] (str (frame-fn-name frame) ":" (.getLineNumber frame))))
       (str/join " <- ")))

(defn- do-with-call-site-sampling
  "Calls `f` with a function returning the call sites, with counts, of the app DB statements made past the first
  [[call-site-threshold]] of them. Must run inside [[t2/with-call-count]], whose counter this chains to."
  [f]
  (let [statements (atom 0)
        call-sites (atom {})
        outer      t2.pipeline/*call-count-thunk*]
    (binding [t2.pipeline/*call-count-thunk* (fn []
                                               (when outer
                                                 (outer))
                                               (when (> (swap! statements inc) call-site-threshold)
                                                 (swap! call-sites update (app-db-call-site) (fnil inc 0))))]
      (f (fn [] @call-sites)))))

(defn- log-call-sites!
  "When the request made more than [[call-site-threshold]] app DB statements, log where the ones past it came from."
  [{:keys [request call-count-fn call-sites-fn]}]
  (when-let [call-sites (some-> call-sites-fn (#(%)) not-empty)]
    (log/infof "%s %s made %d app DB statements; top call sites past the first %d: %s"
               (u/upper-case-en (name (:request-method request))) (:uri request) (call-count-fn) call-site-threshold
               (str/join ", " (for [[site n] (take 5 (sort-by val > call-sites))]
                                (str n " x " site))))))

(defn- log-info
  [{{:keys [status] :or {status -1}} :response, :as info}]
  (record-app-db-statements! info)
  (log-call-sites! info)
  (try
    (let [{:keys [color log-fn]
           :or {color  :default-color
                log-fn identity}
           :as opts}
          (some #(when ((:status-pred %) status) %)
                log-options)]
      (log-fn (u/format-color color (format-info info opts))))
    (catch Throwable e
      (log/errorf "Error logging API request: %s" (ex-message e)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Async Logging                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

;; These functions call `log-info` when appropriate -- right away for non-core.async-channel responses, or after the
;; channel closes for core.async channels.

(defn- log-core-async-response
  "For async responses that return a `core.async` channel, wait for the channel to return a response before logging the
  API request info. `mdc-ctx` is the MDC snapshot from the request thread — restored before logging
  so trace_id/span_id appear in async log lines."
  [{{chan :body, :as _response} :response, :as info} mdc-ctx]
  {:pre [(async.u/promise-chan? chan)]}
  ;; [async] wait for the pipe to close the canceled/finished channel and log the API response
  (a/go
    (let [result (a/<! chan)]
      (try
        (ThreadContext/putAll mdc-ctx)
        (log-info (assoc info :async-status (if (nil? result) "canceled" "completed")))
        (finally
          (ThreadContext/removeAll (keys mdc-ctx)))))))

(defn- log-streaming-response
  "Log a streaming response after it completes. `mdc-ctx` is the MDC snapshot from the request thread."
  [{{streaming-response :body, :as _response} :response, :as info} mdc-ctx]
  ;; [async] wait for the streaming response to be canceled/finished channel and log the API response
  (let [finished-chan (streaming-response/finished-chan streaming-response)]
    (a/go
      (let [result (a/<! finished-chan)]
        (try
          (ThreadContext/putAll mdc-ctx)
          (log-info (assoc info :async-status (name result)))
          (finally
            (ThreadContext/removeAll (keys mdc-ctx))))))))

(defn- logged-response
  "Log an API response. Returns response, possibly modified (i.e., core.async channels will be wrapped); this value
  should be passed to the normal `respond` function.
  Captures MDC context from the request thread so that async log lines include trace_id/span_id."
  [{{:keys [body], :as response} :response, :as info}]
  (let [mdc-ctx (ThreadContext/getImmutableContext)]
    (condp instance? body
      ManyToManyChannel (log-core-async-response info mdc-ctx)
      StreamingResponse (log-streaming-response info mdc-ctx)
      (log-info info)))
  response)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             API Key Usage Analytics                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- api-key-request?
  "Whether `request` authenticated with an API key — the only kind of request that gets recorded. Resolved well
  outside this middleware by `metabase.server.middleware.session/wrap-current-user-info`, so it is already on the
  request we closed over. Everything else pays this one keyword lookup and nothing more."
  [request]
  ;; `:api-key-id` is always and only set by API-key auth
  (some? (:api-key-id request)))

(defn- record-api-key-usage!
  "Record API-key usage analytics for a completed request.

  Hands the recorder the raw `request`/`response` plus the handful of values only this middleware can supply:
  `route-template` (read off the carrier `metabase.server.middleware.route-template-carrier/wrap-route-template-carrier`
  installed on every request — nil for a request that matched no endpoint and for raw-Compojure handlers that bypass
  `defendpoint`, since neither ever fills it in; a dynamic binding wouldn't survive an async `respond` on another
  thread, which is why this is a carrier and not `api/*current-route*` or similar), `duration-ms` (time to `respond`,
  not to the last byte written — for streaming and core.async responses `respond` is called when the response object
  is created, so this is time-to-response, as it is for the CLI usage log), and `occurred-at` (captured here on the
  request thread rather than left for the DB to fill in at INSERT time — the row lands via a scheduled flush, up to
  the flush interval later, so a DB-computed default would record when the flush ran, not when the request happened).

  Best-effort throughout: the recorders swallow their own failures, and this catches anything else, so usage
  analytics can never fail a request or alter its response."
  [request response start-time]
  (when (api-key-request? request)
    (try
      (api-keys.usage/record-api-key-usage!
       request response
       {:route-template (some-> (get request api.macros/route-template-carrier-key) deref)
        :duration-ms    (long (u/since-ms start-time))
        :occurred-at    (t/offset-date-time)})
      (catch Throwable e
        (log/warn e "Error recording API key usage")))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                   Middleware                                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

;; Actual middleware. Determines whether request should be logged, and, if so, creates the info dictionary and hands
;; off to functions above.

(defn- logging-disabled-uris
  "The set of URIs that should not be logged."
  []
  (cond-> #{"/api/logger/logs"}
    (not (server.settings/health-check-logging-enabled)) (into #{"/api/health" "/livez" "/readyz"})))

(defn- should-log-request? [{:keys [^String uri], :as request}]
  ;; don't log calls to health checks or /logger/logs because they clutter up the logs (especially the window in admin)
  ;; with useless lines
  (and (or (request/api-call? request)
           (str/starts-with? uri "/.well-known")
           (str/starts-with? uri "/oauth")
           (contains? #{"/livez" "/readyz"} uri))
       (not ((logging-disabled-uris) uri))))

(defn log-api-call
  "Logs info about request such as status code, number of DB calls, and time taken to complete. Also the write point
  for API-key usage analytics — see [[record-api-key-usage!]]; requests that didn't authenticate with an API key are
  unaffected.

  Console logging and API-key usage recording are independent concerns with independent eligibility: a request
  suppressed from the console log (health checks, `/api/logger/logs`) still has its usage recorded if it
  authenticated with an API key, and vice versa. Neither gates the other."
  [handler]
  (fn [request respond raise]
    (let [should-log? (should-log-request? request)
          api-key?    (api-key-request? request)]
      (if-not (or should-log? api-key?)
        ;; neither concern applies — skip the wrapping entirely
        (handler request respond raise)
        (t2/with-call-count [call-count-fn]
          (do-with-call-site-sampling
           (fn [call-sites-fn]
             (sql-jdbc.execute.diagnostic/capturing-diagnostic-info [diag-info-fn]
               (let [start-time (u/start-timer)
                     respond*   (fn [response]
                                  (when api-key?
                                    (record-api-key-usage! request response start-time))
                                  (when should-log?
                                    (logged-response {:request       request
                                                      :response      response
                                                      :start-time    start-time
                                                      :call-count-fn call-count-fn
                                                      :call-sites-fn call-sites-fn
                                                      :diag-info-fn  diag-info-fn
                                                      :log-context   {:metabase-user-id (or (:metabase-user-id (meta response))
                                                                                            api/*current-user-id*)}}))
                                  (respond response))]
                 (handler request respond* raise))))))))))
