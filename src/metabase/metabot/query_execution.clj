(ns metabase.metabot.query-execution
  "Run a serialized MBQL query on behalf of an agent and return one bounded page of rows."
  (:require
   [clojure.core.async :as a]
   [metabase.api.common :as api]
   [metabase.driver.settings :as driver.settings]
   [metabase.lib.core :as lib]
   [metabase.query-processor.core :as qp]
   [metabase.query-processor.dashboard :as qp.dashboard]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.quoting :as quoting])
  (:import
   (java.util.concurrent ScheduledFuture ScheduledThreadPoolExecutor TimeUnit)))

(set! *warn-on-reflection* true)

(def ^:private query-passthrough-keys
  "The only keys of an incoming query forwarded to the QP.
   Everything else — `:middleware`, `:info`, `:constraints`, and any unknown key — is this namespace's to set,
   because the query map is caller-controlled and an agent that could name its own `:info` would forge
   `query_execution` attribution.
   This whitelist, not the query schema, is what the guarantee rests on.
   The QP strips some of these itself; that is defense in depth, not this boundary's contract."
  [:lib/type :database :stages :parameters])

(def ^:private caller-info-keys
  "The `:info` keys a caller of [[execute-page!]] may set in its options: what a Metabot query run belongs to."
  [:metabot-conversation-id :metabot-message-id :metabot-tool-call-id])

(defn- query-canceled
  "An agent error for a query that did not finish because the request it served was canceled."
  []
  (ex-info (tru "Query canceled: the request ended before the query finished.")
           {:agent-error? true
            :error        :query-canceled}))

(defn- query-timed-out
  "An agent error for a query that was stopped at its time limit."
  [timeout-ms]
  (ex-info (tru "Query timed out: it did not finish within {0} seconds. A narrower query may finish in time."
                (quot timeout-ms 1000))
           {:agent-error? true
            :error        :query-timed-out
            :timeout-ms   timeout-ms}))

(defonce ^:private time-limit-executor
  (delay
    (doto (ScheduledThreadPoolExecutor. 1 (u/thread-factory "metabot-query-time-limit"))
      (.setRemoveOnCancelPolicy true))))

(defn- schedule-time-limit!
  "Call `stop!` after `timeout-ms`. Returns the task, which the caller cancels when the query ends."
  ^ScheduledFuture [timeout-ms stop!]
  (.schedule ^ScheduledThreadPoolExecutor @time-limit-executor ^Runnable stop! (long timeout-ms) TimeUnit/MILLISECONDS))

(defn- do-with-time-limit
  "Call `thunk`, canceling the query it runs on [[qp.pipeline/*canceled-chan*]] after `timeout-ms`.
   Sets `timed-out?` when the limit cancels it."
  [timeout-ms timed-out? thunk]
  ;; Rebinding `*query-timeout-ms*` would also stop the query, but a connection pool opened by this query would keep
  ;; the shorter limit as its leak timeout and kill the connections of every later query on that database.
  (let [canceled-chan qp.pipeline/*canceled-chan*
        task          (schedule-time-limit! timeout-ms (fn []
                                                         (reset! timed-out? true)
                                                         (a/put! canceled-chan ::timed-out)))]
    (try
      (thunk)
      (finally
        (.cancel task false)))))

(defn caller-facing-failure?
  "Whether failed QP `result` is about the query or its database, so that the caller may see its error text.
   The database rejecting the query is one such failure. A failure inside Metabase, such as an app DB lookup, is not:
   its error text can carry app DB SQL and class names."
  [{error-type :error_type :as result}]
  (let [status-code (get-in result [:ex-data :status-code])]
    (boolean
     (or (and status-code (<= 400 status-code 499))
         (qp.error-type/client-error? error-type)
         (qp.error-type/connection-pool-saturated? error-type)
         (contains? #{qp.error-type/db qp.error-type/timed-out} error-type)))))

(defn- run-bounded!
  "Call `run`, a thunk that runs one query through the QP and returns its result, stopping it as [[execute-page!]]
   describes for `options`. Returns the completed result, and throws an agent error for any other."
  [run {:keys [request-canceled-chan timeout-ms]}]
  (let [timeout-ms (some-> timeout-ms (min driver.settings/*query-timeout-ms*))
        timer      (u/start-timer)
        timed-out? (atom false)
        ;; Depending on how far it got, a stopped run comes back from the QP as a failure, as nothing,
        ;; as an exception, or as a completed result holding only the rows read before it stopped.
        ;; Each is reported as what stopped it, so the model never reads it as a broken query or a complete page.
        ;; The database query timeout can stop the run first when it is as short as the limit.
        ;; It stops a query no sooner than that, so a run that lasted as long as the limit was stopped by one of them.
        stopped    #(cond
                      (qp.pipeline/canceled?* request-canceled-chan)
                      (query-canceled)

                      (or @timed-out? (some-> timeout-ms (<= (u/since-ms timer))))
                      (query-timed-out timeout-ms))
        result     (try
                     ;; Each query gets its own channel.
                     ;; The QP closes it when the query ends and writes to it on a timeout.
                     ;; On one channel for the whole turn, either would cancel every later query.
                     ;; A query with a time limit needs its own channel even when no request can cancel it.
                     (qp.pipeline/do-with-own-canceled-chan
                      (or request-canceled-chan (when timeout-ms (a/promise-chan)))
                      (if timeout-ms
                        #(do-with-time-limit timeout-ms timed-out? run)
                        run))
                     (catch Throwable e
                       (throw (or (stopped) e))))]
    (when-let [e (stopped)]
      (throw e))
    (when-not (= (:status result) :completed)
      (throw (ex-info (if-let [error (:error result)]
                        (tru "Query failed: {0}" (quoting/quoted error))
                        (tru "Query failed: unknown error"))
                      {:agent-error?       true
                       :error              :query-failed
                       :query-error        (:error result)
                       :caller-facing?     (caller-facing-failure? result)
                       ;; The QP's own refusal, as opposed to an error from the database.
                       :permissions-error? (= :missing-required-permissions (:error_type result))})))
    result))

(defn- row-constraints
  "The QP `:constraints` that cap a run at `row-limit` rows, aggregated or not."
  [row-limit]
  {:max-results           row-limit
   :max-results-bare-rows row-limit})

(defn- run-link
  "The keys of the option `:info` that [[execute-page!]] describes, which name what a run belongs to."
  [options]
  (select-keys (:info options) caller-info-keys))

(defn- execute!
  "Run a serialized MBQL query through the QP with the standard agent userland preparation.
   Caps this call's rows at `row-limit` (within the backend's 2000/10000 userland ceilings) and records the run
   under `context`, stopping it as [[execute-page!]] describes for `options`."
  [serialized-query row-limit context options]
  (let [query (-> (select-keys serialized-query query-passthrough-keys)
                  (assoc :middleware {:js-int-to-string? true})
                  qp/userland-query-with-default-constraints
                  (assoc :constraints (row-constraints row-limit)
                         ;; `info` is the caller's code speaking, never the query map: see [[query-passthrough-keys]].
                         :info        (merge (run-link options)
                                             {:executed-by api/*current-user-id*
                                              :context     context})))]
    (run-bounded! #(qp/process-query query) options)))

(defn- page
  "The page `{:cols :rows :returned :truncated?}` of a `result` run for `row-limit` rows and one more.
   The extra row only shows that more rows exist, and is dropped."
  [result row-limit]
  (let [all-rows   (vec (get-in result [:data :rows]))
        truncated? (> (count all-rows) row-limit)
        rows       (cond-> all-rows truncated? (subvec 0 row-limit))]
    {:cols       (get-in result [:data :cols])
     :rows       rows
     :returned   (count rows)
     :truncated? truncated?}))

(defn execute-page!
  "Run `serialized-query` for one page of at most `row-limit` rows, recorded under the QP `context`.
   Returns `{:cols :rows :returned :truncated?}`.
   The `truncated?` flag is true only when more rows exist, so a result that fills the page exactly is complete.
   A query failure throws an agent error with the QP's error text in quotes.
   Its ex-data is `{:agent-error? true :error :query-failed :query-error <QP error text or nil>}`, with a true
   `:permissions-error?` when the QP refused the query because the current user may not run it, and a true
   `:caller-facing?` when [[caller-facing-failure?]] accepts the failure.

   Two options stop a run early, each with an agent error of its own:
   - `:request-canceled-chan`, a promise channel that receives a value when the request being served is canceled.
     The error is `:query-canceled`.
   - `:timeout-ms`, a time limit for the run. The database query timeout still applies when it is shorter.
     The error is `:query-timed-out`, with the shorter of the two limits as `:timeout-ms`.

   The option `:info` names what the run belongs to, for its QueryExecution: `:metabot-conversation-id`,
   `:metabot-message-id` and `:metabot-tool-call-id`. Any other key in it is dropped."
  ([serialized-query row-limit context]
   (execute-page! serialized-query row-limit context nil))
  ([serialized-query row-limit context options]
   ;; Fetch one row past the limit so truncation is observed rather than inferred from a full page.
   ;; Dropping the probe row keeps `(last rows)` a real page boundary.
   (page (execute! serialized-query (inc row-limit) context options) row-limit)))

(defn execute-question-page!
  "Run a saved question with values for its own template tags. Returns and throws as [[execute-page!]].
   The card runner applies the stored targets and types and checks the user's access to the question."
  [card parameters row-limit context options]
  (let [run #(qp/process-query-for-card
              card :api
              :parameters  parameters
              :context     context
              :constraints (row-constraints (inc row-limit))
              :middleware  {:process-viz-settings?              false
                            :skip-result-metadata-persistence? true}
              ;; As for dashboard cards, read grouped rows even when the visualization is a pivot.
              :make-run    (fn [_run-card-query _export-format]
                             (fn [query info]
                               (-> query
                                   (update :info merge info (run-link options))
                                   (lib/update-query-stage -1 dissoc :pivot)
                                   qp/userland-query
                                   (qp/process-query nil)))))]
    (page (run-bounded! run options) row-limit)))

(defn- absolute-parameter-stages
  "`query` with each parameter target's negative `:stage-number` counted from the first stage instead, so the target
   keeps its stage when stages are appended. Models and metrics target their last stage as `-1`, and temporal-unit
   parameters the stage before it as `-2`."
  [query]
  (let [stage-count (count (:stages query))]
    (update query :parameters
            (fn [parameters]
              (mapv (fn [{:keys [target] :as parameter}]
                      (if (neg-int? (some-> target lib/parameter-target-dimension-options :stage-number))
                        (update parameter :target lib/update-parameter-target-dimension-options
                                #(update % :stage-number + stage-count))
                        parameter))
                    parameters)))))

(defn- with-stages-on-top
  "The card `query`, as the dashboard runs it, with `stages` appended to read its rows.
   A native last stage gets the card's saved result metadata, if it has any.
   Removes model metadata from `:info` because the added stages can change the output columns."
  [query card stages]
  ;; The appended stages name a native stage's columns through the card's saved metadata. A SQL card saved and never
  ;; run has none, and then only stages that name none of its columns can run.
  (let [native-cols (when (= :mbql.stage/native (:lib/type (peek (:stages query))))
                      (:result_metadata card))]
    (-> query
        absolute-parameter-stages
        (cond-> native-cols
          (lib/update-query-stage -1 assoc :lib/stage-metadata (lib/->normalized-stage-metadata native-cols)))
        (update :stages into stages)
        ;; It describes the card's own columns, which an aggregating stage replaces
        (update :info dissoc :metadata/model-metadata :metadata/own-model-query?))))

(defn execute-dashcard-page!
  "Run the query of `card` on `dashcard` of `dashboard` with the dashboard filter values `parameters`
   (`{:id :value}` maps), as the dashboard runs it for the current user, for one page of at most `row-limit` rows.
   With `stages`, MBQL 5 stages written over the card's columns, those stages run on top of the card's query and the
   page holds their rows. With `include-pivot?`, use the card's pivot runner and saved visualization settings.
   The run is recorded under the QP `context`, and the values are not stored as the user's last-used ones.
   Returns and throws as [[execute-page!]], which also describes `options`."
  [{:keys [dashboard dashcard card parameters stages include-pivot?]} row-limit context options]
  (let [run #(qp.dashboard/process-query-for-dashcard
              :dashboard                  dashboard
              :dashcard                   dashcard
              :card                       card
              :parameters                 parameters
              :context                    context
              :export-format              :api
              :save-last-used-parameters? false
              :constraints                (row-constraints (inc row-limit))
              ;; A capped run's fingerprints would replace the ones a full run stored on the card
              :middleware                 {:js-int-to-string?                 true
                                           :skip-result-metadata-persistence? true}
              ;; The card's `:info` stays on the query, so the QP checks the run as a run of the card.
              :make-run                   (fn [run-card-query _export-format]
                                            (fn [query info]
                                              (let [query (update query :info merge info (run-link options))]
                                                (if include-pivot?
                                                  (run-card-query query nil)
                                                  ;; Plain and staged reads both use the card's grouped rows.
                                                  (-> query
                                                      (lib/update-query-stage -1 dissoc :pivot)
                                                      (cond-> (seq stages) (with-stages-on-top card stages))
                                                      qp/userland-query
                                                      (qp/process-query nil)))))))]
    (page (run-bounded! run options) row-limit)))

(defn response-cols
  "The agent-facing description of result `cols`: name, display name, and qualified type names."
  [cols]
  (mapv (fn [{:keys [name base_type effective_type display_name]}]
          (cond-> {:name         name
                   :base_type    (u/qualified-name base_type)
                   :display_name display_name}
            effective_type (assoc :effective_type (u/qualified-name effective_type))))
        cols))
