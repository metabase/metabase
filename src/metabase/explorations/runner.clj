(ns metabase.explorations.runner
  "The work an exploration does in the background, as two plain functions:

    [[plan-thread!]]  — ask the LLM which charts to build, and materialize them as
                        `:model/ExplorationQuery` rows
    [[run-query!]]    — run one query's MBQL through the QP and store the result

  Each is idempotent for calling from MQ."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.analytics-interface.core :as analytics.interface]
   [metabase.analytics.core :as analytics]
   [metabase.contextual-interestingness.core :as contextual-interestingness]
   [metabase.explorations.db :as explorations.db]
   [metabase.explorations.interestingness :as explorations.interestingness]
   [metabase.explorations.models.exploration-query :as exploration-query]
   [metabase.explorations.models.exploration-query-result :as exploration-query-result]
   [metabase.explorations.models.exploration-thread :as exploration-thread]
   [metabase.explorations.query-plan :as explorations.query-plan]
   [metabase.explorations.query-plan.context :as qp.context]
   [metabase.explorations.query-plan.variants :as qp.variants]
   [metabase.interestingness.core :as interestingness]
   [metabase.lib.core :as lib]
   [metabase.permissions.core :as perms]
   [metabase.queries.models.stored-result :as stored-result]
   [metabase.queries.models.stored-result-use :as stored-result-use]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.core :as qp]
   [metabase.request.core :as request]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.time Duration OffsetDateTime)))

(set! *warn-on-reflection* true)

;;; ------------------------------------- Prometheus metrics -------------------------------------

(defn- pending-query-depth
  "Number of `exploration_query` rows currently awaiting execution."
  []
  (explorations.db/pending-query-count))

(defn- oldest-pending-age-seconds
  "Age in seconds of the oldest still-pending `exploration_query`, or 0 when the queue is empty.
  Computed as `now - min(created_at)` so it keeps climbing while the runner is stalled."
  []
  (if-let [oldest (explorations.db/oldest-pending-query-created-at)]
    (max 0 (.toSeconds (Duration/between ^OffsetDateTime oldest (OffsetDateTime/now))))
    0))

(defmethod analytics/pull-collector ::queue [_]
  {:min-interval-s 30
   :f (fn []
        (analytics.interface/set-gauge! :metabase-explorations/pending-queue-depth
                                        (pending-query-depth))
        (analytics.interface/set-gauge! :metabase-explorations/oldest-pending-age-seconds
                                        (oldest-pending-age-seconds)))})

(defn- record-query-outcome!
  "Bump the `queries-processed` counter for a terminal query `status` (\"done\" / \"error\")."
  [status]
  (analytics.interface/inc! :metabase-explorations/queries-processed {:status status}))

(defn- serialize-result
  "Run `cache.impl/do-with-serialization` against a single QP result, returning the gzipped+nippy
  byte array.

  Mirrors the prep step the QP's own result-cache middleware does (see
  `metabase.query-processor.middleware.cache/add-object-to-cache!`):
  `:json_query` and `:preprocessed_query` are passed through
  `lib/prepare-for-serialization` so the metadata provider — a record
  holding caching atoms that Nippy can't freeze — is stripped before
  serialization. Without this prep, Nippy chokes on the `Atom` inside the
  mp the moment we hand it a qp-result whose input query is a MBQL 5 value
  with `:lib/metadata` still attached."
  ^bytes [qp-result]
  (qp/do-with-serialization
   (fn [in result-fn]
     (in (cond-> qp-result
           (map? qp-result) (-> (m/update-existing :json_query lib/prepare-for-serialization)
                                (m/update-existing :preprocessed_query lib/prepare-for-serialization))))
     (result-fn))))

(defn- compute-data-access-token
  "The creator's effective-data-access token for a query over Database `db-id` with `resolved-source-ids` (its
  [[query-perms/query->resolved-source-ids]]) — the sandbox/impersonation/routing fingerprint the query is computed
  under, stored on the `StoredResult` and on the `ExplorationQuery` itself, and compared against a viewer's token
  to gate reads. Must be called inside the creator's `with-current-user` (+ routing-on) binding."
  [db-id resolved-source-ids]
  (perms/data-access-token {:database-id db-id
                            :table-ids   (:table-ids resolved-source-ids)}))

(defn- finalize-row!
  "If `row` carries a nil `:dataset_query` (planner deferred the MBQL build),
  resolve the per-row context, invoke `qp.variants/dataset-query` and
  `qp.variants/query-name` for the row's variant, persist both and the context's
  `:params` back onto the row, and return the updated row. Throws when the
  context can't be built or when the variant's `dataset-query` returns nil
  (e.g. top-K discovery returned no rows) — the caller's catch handler
  records it as a row-level error."
  [row]
  (if (:dataset_query row)
    row
    (let [ctx (qp.context/build-row-context row)]
      (when-not ctx
        (throw (ex-info "Could not build context for row"
                        {:row-id (:id row)})))
      (let [variant (:query_type row)
            dq      (qp.variants/dataset-query variant ctx)
            nm      (qp.variants/query-name variant ctx)]
        (when (nil? dq)
          (throw (ex-info "Could not build dataset_query for row (discovery returned no values?)"
                          {:row-id (:id row) :variant variant})))
        (let [resolved-source-ids (query-perms/query->resolved-source-ids dq)
              stamp               {:dataset_query       dq
                                   :name                nm
                                   :params              (:params ctx)
                                   :data_access_token   (compute-data-access-token (:database_id row)
                                                                                   resolved-source-ids)
                                   :resolved_source_ids (query-perms/stamped-resolved-source-ids dq
                                                                                                 resolved-source-ids)}]
          (exploration-query/update-queries! [(assoc stamp :id (:id row))])
          (merge row stamp))))))

(defn- safe-chart-config
  "Best-effort `qp-result->chart-config`. Returns nil on failure (>2 cols,
  no numeric measure, unexpected shape, or any throw)."
  [exploration-query qp-result]
  (try
    (explorations.interestingness/qp-result->chart-config exploration-query qp-result)
    (catch Throwable e
      (log/warnf e "Failed to build chart-config for ExplorationQuery %d" (:id exploration-query))
      nil)))

(defn- safe-deep-stats
  "Best-effort deep `compute-chart-stats`. Returns nil on failure. Stored on
  the result row so summarization, chart-detail UIs, and any other consumer
  read the cached stats instead of re-running the pipeline against the
  serialized result blob."
  [exploration-query chart-config]
  (when chart-config
    (try
      (interestingness/compute-chart-stats chart-config {:deep? true})
      (catch Throwable e
        (log/warnf e "Failed to compute chart stats for ExplorationQuery %d" (:id exploration-query))
        nil))))

(defn- safe-score
  "Best-effort interestingness score. Reuses the pre-computed `stats` so we
  don't run the stats pipeline twice. Logs and returns nil on any failure so
  the worker still persists the result row — a scoring bug must never flip a
  successful query to errored.

  At `debug` level, logs the full statistical breakdown (non-degeneracy / signal /
  structure sub-scores + chart-type) so the blended score isn't a black box when
  diagnosing why a chart did or didn't earn the \"potentially interesting\" marker."
  [exploration-query chart-config stats]
  (try
    (when (and chart-config stats)
      (let [breakdown (interestingness/chart-interestingness chart-config stats)]
        (log/debugf "Statistical interestingness for ExplorationQuery %d (thread %d): %s"
                    (:id exploration-query) (:exploration_thread_id exploration-query) (pr-str breakdown))
        (:score breakdown)))
    (catch Throwable e
      (log/warnf e "Failed to compute interestingness for ExplorationQuery %d"
                 (:id exploration-query))
      nil)))

(defn- claim-analysis-if-ready!
  "Atomically stamp BOTH `exploration_thread.analysis_started_at` AND `completed_at` from NULL to
  NOW() iff every query on the thread has reached a terminal status (anything other than `pending`).
  Returns true iff this caller was the one that claimed it"
  [thread-id]
  (pos? (exploration-thread/claim-thread-analysis! thread-id (OffsetDateTime/now))))

(defn maybe-complete-thread!
  "Invoke after any state transition that could be the last unit of work for `thread-id`
  (a query reaching a terminal status). If this call is the one that claims the thread's
  completion, it has already stamped `completed_at` (the write the UI polls on) atomically — see
  [[claim-analysis-if-ready!]]. Safe to call repeatedly: subsequent calls are no-ops thanks to the
  `analysis_started_at IS NULL` predicate.

  `thread-id` may be nil (e.g. the runner couldn't resolve the thread for a now-deleted
  query); in that case this is a no-op."
  [thread-id]
  (when (and thread-id (claim-analysis-if-ready! thread-id))
    (log/infof "Exploration thread %d: queries+scoring done" thread-id)))

(defn- exploration-creator-id
  "Walk EQ → ExplorationThread → Exploration.creator_id for stamping onto the stored_result."
  [exploration-query]
  (explorations.db/exploration-creator-id-for-thread (:exploration_thread_id exploration-query)))

(defn- exploration-id
  "Walk EQ → ExplorationThread → Exploration.id for recording the stored_result_use reference."
  [exploration-query]
  (explorations.db/thread-exploration-id (:exploration_thread_id exploration-query)))

(defn- variant-note
  "Human phrase for a chart's breakdown variant + params, or nil for the plain `default`
  (which adds no breakdown beyond the bare metric × dimension)."
  [query-type params]
  (case query-type
    "temporal-pattern-day"  "aggregated by day-of-week"
    "temporal-pattern-hour" "aggregated by hour-of-day"
    "time-facet"            "one line per dimension value, over time"
    "top-n-other"           (str "top " (:k params) " values, remainder grouped as Other")
    "filtered-subset"       (let [vs (:filter_values params)]
                              (str "restricted to "
                                   (if (and (sequential? vs) (= 1 (count vs)))
                                     (str (first vs))
                                     (str (count vs) " selected values"))))
    "per-value-time-series" "a single dimension value, tracked over time"
    nil))

(defn- slicing-note
  "Compact, explicit description of how a chart is sliced — its breakdown variant and/or
  segment filter — handed to the contextual scorer/describer so fan-out siblings of one
  metric × dimension get distinct, accurate descriptions instead of collapsing together.
  Returns nil for a plain unsegmented default breakdown (nothing to call out)."
  [row]
  (let [segment-name (when-let [sid (:segment_id row)]
                       (explorations.db/segment-name sid))
        variant      (variant-note (:query_type row) (:params row))
        parts        (cond-> []
                       variant      (conj variant)
                       segment-name (conj (str "filtered to segment \"" segment-name "\"")))]
    (when (seq parts)
      (str/join "; " parts))))

(defn- build-score-context
  "Resolve the *expensive* inputs the contextual scorer needs from `exploration-query`: the
  (trimmed, non-blank) source Card description and the compiled SQL of the dataset_query.
  Called only after the cheap gates in [[safe-score+describe]] (chart-config present, creator
  known, non-blank thread prompt) have passed, so the Card select and SQL compile never run for
  charts that won't be scored."
  [exploration-query]
  {:card-description (when-let [card-id (:card_id exploration-query)]
                       (some-> (explorations.db/card-description card-id)
                               str/trim
                               not-empty))
   :sql              (contextual-interestingness/dataset-query->sql (:dataset_query exploration-query))})

(defn- safe-score+describe
  "Best-effort combined contextual scorer + describer for one chart, returning

      {:score :chart-description :metric-description}

  `:metric-description` is always the *effective* description: the Card's own when it has one,
  the generated one otherwise.

  `stats` are the deep stats [[safe-deep-stats]] already computed for this chart. Nil-safe — the
  scorer computes its own when we have none.

  Returns nil whenever scoring isn't applicable (no prompt, no chart-config, no creator) or
  anything throws, so a scoring failure can never break the query lifecycle."
  [exploration-query chart-config stats creator-id]
  ;; Bind the creator so the LLM call is attributed, permission-checked, and usage-limited as them
  ;; rather than as whoever triggered this run.
  (try
    (when-let [thread-id (and chart-config (:exploration_thread_id exploration-query))]
      (if (nil? creator-id)
        (log/warnf "Skipping contextual interestingness for ExplorationQuery %d: no creator-id on exploration"
                   (:id exploration-query))
        (let [prompt (explorations.db/thread-prompt thread-id)]
          (when-not (str/blank? prompt)
            (let [{:keys [card-description sql]} (build-score-context exploration-query)]
              (request/with-current-user creator-id
                (when-let [result (some-> (contextual-interestingness/score-and-describe-chart
                                           {:chart-config     chart-config
                                            :stats            stats
                                            :card-description card-description
                                            :chart-slicing    (slicing-note exploration-query)
                                            :sql              sql
                                            :context-string   prompt})
                                          (update :metric-description #(or card-description %)))]
                  (log/debugf "Contextual interestingness for ExplorationQuery %d (thread %d): score=%s reasoning=%s chart-description=%s"
                              (:id exploration-query)
                              (:exploration_thread_id exploration-query)
                              (:score result)
                              (pr-str (:reasoning result))
                              (pr-str (:chart-description result)))
                  result)))))))
    (catch Throwable e
      (log/warnf e "Failed to compute contextual interestingness for ExplorationQuery %d"
                 (:id exploration-query))
      nil)))

(defn- compute-query-result
  "The slow half of running `row`: the warehouse query, its serialization, and the chart-config /
  stats / scores (`safe-score+describe` makes an LLM call). Returns everything
  [[persist-query-result!]] needs to write.

  Deliberately holds no transaction.

  Must be called inside the creator's `request/with-current-user` binding — [[run-query!]] holds it
  — so the snapshot reflects the creator's own lens: sandboxing, connection impersonation, and
  database routing are all applied by the QP's own middleware, and only to a bound user. The same
  lens is captured as a `:data_access_token` so non-creator readers can be gated against it."
  [row creator-id]
  (let [db-id        (:database_id row)
        qp-result           (qp.variants/pin-other-last
                             (:query_type row)
                             (qp/process-query
                              (qp/userland-query-with-default-constraints
                               (:dataset_query row)
                               {:context :exploration})))
        resolved-source-ids (query-perms/query->resolved-source-ids (:dataset_query row) (:resolved_source_ids row))
        token               (compute-data-access-token db-id resolved-source-ids)
        chart-config        (safe-chart-config row qp-result)
        stats               (safe-deep-stats row chart-config)]
    {:creator-id          creator-id
     :db-id               db-id
     :bytes               (serialize-result qp-result)
     :row-count           (:row_count qp-result)
     :token               token
     :resolved-source-ids (query-perms/stamped-resolved-source-ids (:dataset_query row) resolved-source-ids)
     :stats               stats
     :score               (safe-score row chart-config stats)
     :ctx                 (safe-score+describe row chart-config stats creator-id)}))

(defn- persist-query-result!
  "Write what [[compute-query-result]] produced and flip the query to `done` transactionally.

  Returns false when a peer delivery already persisted this query."
  [row ^OffsetDateTime started {:keys [creator-id db-id bytes row-count token resolved-source-ids stats score ctx]}]
  (try
    (t2/with-transaction [_conn]
      (let [sr-id (first (stored-result/create-stored-results! [{:result_data         bytes
                                                                 :creator_id          creator-id
                                                                 :database_id         db-id
                                                                 :dataset_query       (:dataset_query row)
                                                                 :row_count           row-count
                                                                 :data_access_token   token
                                                                 :resolved_source_ids resolved-source-ids}]))]
        (exploration-query-result/create-query-results!
         [{:exploration_query_id             (:id row)
           :stored_result_id                 sr-id
           :chart_stats                      stats
           :interestingness_score            score
           :contextual_interestingness_score (:score ctx)
           :metric_description               (:metric-description ctx)
           :chart_description                (:chart-description ctx)}])
        ;; Record the (exploration -> stored_result) reference for lifecycle/GC tracking.
        (stored-result-use/create-stored-result-uses! [{:stored_result_id sr-id
                                                        :exploration_id   (exploration-id row)}])
        (exploration-query/update-queries! [{:id (:id row) :status      "done"
                                             :started_at  started
                                             :finished_at (OffsetDateTime/now)}])))
    true
    (catch Exception e
      (if (explorations.db/query-result-exists? (:id row))
        (do (log/infof "ExplorationQuery %d was already completed by a peer; discarding this run's duplicate result"
                       (:id row))
            false)
        (throw e)))))

(defn run-query!
  "Execute the pending `ExplorationQuery` `query-id`, flip it to `done`, and return its thread id.

  Also returns the thread id — without re-running anything — for a query that is *already* in a
  terminal status (`done`, `error`, or `canceled`): the delivery that reached that status may have
  persisted the outcome but then failed to run its follow-up completion check, and the redelivery is
  what re-runs that check (which is idempotent). Skipping it there could strand the thread short of
  completion — the `error` case especially, since a failed query's own completion check is the one
  most likely to have been lost. Returns nil only when the query is still `pending` (or on a
  canceled thread — where `runnable-query` declines it), or gone."
  [query-id]
  (if-let [row (explorations.db/runnable-query query-id)]
    (let [creator-id (exploration-creator-id row)]
      (when-not creator-id
        ;; `exploration.creator_id` is NOT NULL, so this means the exploration was deleted out from
        ;; under the row. Refuse rather than falling back to an unbound (unrestricted) run.
        (throw (ex-info "Cannot run exploration query: its exploration has no creator"
                        {:query-id query-id})))
      (request/with-current-user creator-id
        (let [row      (finalize-row! row)
              started  (OffsetDateTime/now)
              computed (compute-query-result row creator-id)]
          (when (persist-query-result! row started computed)
            (record-query-outcome! "done"))
          (:exploration_thread_id row))))
    (explorations.db/finished-query-thread-id query-id)))

(mu/defn missing-required-filter? :- :boolean
  "Whether a query failed with `error` because it lacks a Table's required filter."
  [error :- (ms/InstanceOfClass Throwable)]
  (= :metabase.lib.required-filter/missing-required-filter (:type (ex-data error))))

(mu/defn fail-query! :- [:maybe ms/PositiveInt]
  "Terminally mark `query-id` as `error` with the message of `error`, the user-visible failure state the UI
  renders. Also count a required filter rejection when that is what `error` is. Returns the query's thread id, or
  nil when the query no longer exists.

  No-ops on a row that is no longer `pending` (a later delivery succeeded, or it was canceled)."
  [query-id :- ms/PositiveInt
   error    :- (ms/InstanceOfClass Throwable)]
  (let [thread-id (explorations.db/query-thread-id query-id)]
    (when (pos? (exploration-query/fail-pending-query! query-id (ex-message error) (OffsetDateTime/now)))
      (record-query-outcome! "error")
      (when (missing-required-filter? error)
        (analytics.interface/inc! :metabase-required-filter/rejections {:source "exploration"})))
    thread-id))

(defn- canceled-mid-plan-cleanup!
  "Planner-race repair: the user can cancel a thread *after* the plan message was published but
  *before* the planner inserted its rows. The cancel endpoint's bulk pending→canceled UPDATE only
  saw the rows that existed at cancel time; rows the planner inserted after that are still `pending`
  on a canceled thread. Flip them so the query table matches its owning thread's terminal state."
  [thread-id]
  (when (explorations.db/thread-canceled? thread-id)
    (exploration-query/cancel-pending-queries-for-thread! thread-id)))

(defn plan-thread!
  "Run the LLM planner for `thread-id`, materializing its `ExplorationQuery` rows. Idempotent for MQ."
  [thread-id]
  (let [thread   (explorations.db/thread-planning-state thread-id)
        planned? (cond
                   ;; `restart` deletes and re-creates a thread's work; a message for a thread that
                   ;; no longer exists is a no-op.
                   (nil? thread)
                   false

                   ;; The user canceled between publishing the message and delivering it. Don't
                   ;; spend an LLM call on work nobody is waiting for.
                   (:canceled_at thread)
                   (do (log/infof "Exploration thread %d was canceled; skipping planning" thread-id)
                       false)

                   ;; A plan that produced no queries completes its thread without inserting any
                   ;; ExplorationQuery rows, so the row-existence check below can't tell it apart from
                   ;; a never-planned thread. `analysis_started_at` — claimed once, synchronously,
                   ;; when the thread has no pending work — catches that case, so a redelivered plan
                   ;; message can't re-run the planner and resurrect a completed exploration.
                   (:analysis_started_at thread)
                   (do (log/infof "Exploration thread %d already completed its analysis; skipping planning" thread-id)
                       false)

                   (explorations.db/thread-has-queries? thread-id)
                   (do (log/infof "Exploration thread %d is already planned; skipping" thread-id)
                       false)

                   :else
                   (do (explorations.query-plan/generate-query-plan! thread-id)
                       true))]
    (canceled-mid-plan-cleanup! thread-id)
    planned?))

(defn fail-plan!
  "Durably record that the queue gave up on planning `thread-id`: write the same terminal state
  the planner's own failure path does (transcript, planning-failed doc, terminal stamp), so the
  client stops polling and sees why instead of an exploration that silently never fills in.
  `message` is the error that exhausted the retries.

  A thread that already has query rows is left alone - planning succeeded there, and a failing
  duplicate delivery must not stamp 'planning failed' over work that is in flight. Also flips any
  rows a canceled thread left `pending`."
  [thread-id message]
  (explorations.query-plan/record-terminal-planning-failure! thread-id message)
  (canceled-mid-plan-cleanup! thread-id))

(defn pending-query-ids
  "Ids of `thread-id`'s queries still awaiting execution."
  [thread-id]
  (explorations.db/pending-query-ids-for-thread thread-id))
