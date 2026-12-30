(ns metabase.search.core
  "NOT the API namespace for the search module!! See [[metabase.search]] instead."
  (:require
   [environ.core :as env]
   [metabase.analytics-interface.core :as analytics]
   [metabase.analytics.core :as analytics.core]
   [metabase.app-db.core :as mdb]
   [metabase.collections.models.collection :as collection]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.lib-be.core :as lib-be]
   [metabase.search.config :as search.config]
   [metabase.search.debug :as search.debug]
   [metabase.search.engine :as search.engine]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.ingestion.query :as search.ingestion.query]
   [metabase.search.instrumentation :as search.instrumentation]
   [metabase.search.lease :as search.lease]
   [metabase.search.spec :as search.spec]
   [metabase.search.util :as search.util]
   [metabase.search.worktree :as search.worktree]
   [metabase.settings.core :as setting]
   [metabase.startup.core :as startup]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [potemkin :as p]))

(set! *warn-on-reflection* true)

(comment
  search.engine/keep-me
  search.config/keep-me
  search.impl/keep-me)

(p/import-vars
 [search.config
  SearchableModel]
 [search.debug
  diagnose]
 [search.instrumentation
  with-operation
  with-permit-attempt
  with-stage]
 [search.engine
  model-set]
 [search.worktree
  build-worktree-index!]
 [search.impl
  available-models
  search
  ranked-results
  search-results
  ;; We could avoid exposing this by wrapping `query-model-set` and `search` with it.
  search-context]
 [search.ingestion
  bulk-ingest!]
 [search.ingestion.query
  max-searchable-value-length
  searchable-value-trim-sql]
 [search.spec
  explode-camel-case
  indexed-model?
  search-model-spec
  spec
  specifications]
 [search.util
  collapse-id
  indexed-entity-id->model-index-id
  indexed-entity-id->model-pk
  tsv-language
  to-tsquery-expr
  weighted-tsvector])

(defmethod analytics.core/known-labels :metabase-search/index-updates
  [_]
  (for [model (keys (search.spec/specifications))]
    {:model model}))

(defmethod analytics.core/known-labels :metabase-search/index-reindexes
  [_]
  (for [model (keys (search.spec/specifications))]
    {:model model}))

(defmethod analytics.core/known-labels :metabase-search/appdb-index-batches-skipped
  [_]
  [{:table-type :active} {:table-type :pending}])

(defmethod analytics.core/known-labels :metabase-search/index-documents-skipped
  [_]
  (for [model (keys (search.spec/specifications))]
    {:model model}))

;; Holds a volatile that names the refresh job allowed to publish. Replacing it, as a restart does, retires any
;; job still running against the old one.
(def ^:private engine-refresh
  (system/mutable-component-handle ::engine-refresh (constantly nil)))

(defn- bit [x]
  (if x 1 0))

(defn- refresh-engine-gauges! [job-box]
  (let [{:keys [default mismatch?]} (search.engine/default-selection)
        active                      (set (search.engine/active-engines default))
        ;; Capability checks can probe the app DB, so finish them before taking the lock.
        gauges                      (mapv (fn [engine]
                                            [{:engine (name engine)}
                                             (bit (= default engine))
                                             (bit (= :ok (search.engine/engine-status engine active)))])
                                          (search.engine/known-engines))]
    ;; A DB probe can finish after cancellation. Only publish while this job is still the current one.
    (mc/with-slot-lock engine-refresh
      (when (identical? job-box @engine-refresh)
        (analytics/set-gauge! :metabase-search/engine-configuration-mismatch (bit mismatch?))
        (doseq [[labels default? active?] gauges]
          (analytics/set-gauge! :metabase-search/engine-default labels default?)
          (analytics/set-gauge! :metabase-search/engine-active labels active?))))))

;; Checking pgvector support can hit the app DB. Keep it off the scrape thread, and run one refresh at a time.
(defn- request-engine-refresh! []
  (when (mdb/db-is-set-up?)
    (mc/with-slot-lock engine-refresh
      (let [job-box (system/ensure-started! engine-refresh #(volatile! nil) #(some-> @% future-cancel))]
        (when (or (nil? @job-box) (realized? @job-box))
          (vreset! job-box
                   (future
                     (try
                       ;; Futures inherit the caller's bindings. Probe the instance even from a worktree.
                       (mdb/with-default-worktree-scope
                         (refresh-engine-gauges! job-box))
                       (catch InterruptedException e (throw e))
                       (catch Exception e
                         (log/warn e "Failed to refresh search engine metrics"))))))))))

;; An early scrape can consume the refresh interval before the app DB is ready, or start a refresh that reads the
;; settings before config.yml applies. Stopping retires that refresh, so it can't publish over this one.
(defmethod startup/def-startup-logic! ::engine-gauges [_]
  (system/stop! engine-refresh)
  (request-engine-refresh!))

(defmethod analytics.core/known-labels :metabase-search/reindex-lease-events
  [_]
  ;; In-place search keeps no index, so it never takes a lease.
  (for [engine (map name (remove #{:search.engine/in-place} (search.engine/known-engines)))
        event  [:acquired :busy :taken-over :heartbeat-error :lost :coordinate-obsolete :release-error
                :refused-in-transaction :cleanup-error :timeout :worker-stuck]]
    {:engine engine, :event event}))

(defmethod analytics.core/pull-collector ::engine-gauges [_]
  {:min-interval-s 60
   :f              request-engine-refresh!})

(defn supports-index?
  "Does this instance support a search index, of any sort?"
  []
  (seq (search.engine/active-engines)))

(defn index-not-found?
  "Whether `e`, or an exception in its cause chain, says that no search index can serve the query. See
  [[metabase.search.engine/results]]."
  [e]
  (boolean (:search/index-not-found? (u/all-ex-data e))))

(defn- report-failure!
  "Log an `operation` failure and count it unless it is expected contention or a lease abort."
  [operation e]
  (if (or (= ::index-busy (:type (ex-data e)))
          (search.lease/expected-abort? e))
    (log/infof "Search %s stopped safely: %s" operation (ex-message e))
    (do
      (log/errorf "Search %s failed: %s" operation (ex-message e))
      (analytics/inc! :metabase-search/index-error))))

(defn- with-engine-lease
  [engine operation thunk]
  ;; A forced-synchronous run is a single-process test scenario: there is no other node to coordinate with, and the
  ;; index writes should stay on the caller's connection (and roll back with a test's transaction). Leases refuse to
  ;; be acquired inside a transaction, so skipping acquisition here is what lets those tests exist at all.
  (if search.ingestion/*force-sync*
    {:acquired? true, :result (thunk)}
    (let [{:keys [acquired?] :as outcome}
          (search.lease/do-with-lease (search.lease/coordinates engine) thunk)]
      (when-not acquired?
        (log/infof "Skipping search %s for %s; a rebuild is already running" operation engine))
      outcome)))

(defn check-for-removed-env-vars!
  "Fail startup when the removed MB_SEMANTIC_SEARCH_ENABLED kill switch is false, and would have been
  required to disable the engine, naming the exact configuration change that keeps semantic search off.
  Otherwise log a warning, with migration guidance when a true value does not match the active engines."
  []
  (when-some [legacy-value (env/env :mb-semantic-search-enabled)]
    (let [base-msg      "MB_SEMANTIC_SEARCH_ENABLED is no longer supported."
          remove-detail "Remove it from your configuration."]
      ;; An empty value has no boolean meaning, but its presence still warrants removing the obsolete variable.
      (if (empty? legacy-value)
        (log/warn (str base-msg " " remove-detail))
        (let [enabled?             (setting/string->boolean legacy-value)
              engines              (search.engine/supported-engines)
              semantic-default?    (= :search.engine/semantic (first engines))
              semantic-additional? (contains? (set (search.engine/additional-engines))
                                              :search.engine/semantic)
              semantic-supported?  (contains? (set engines) :search.engine/semantic)
              semantic-active?     (or semantic-default? semantic-additional?)
              fallback             (when semantic-default? (second engines))
              ;; Each case is a complete sentence so the remediation remains actionable.
              error-detail         (when-not enabled?
                                     (cond
                                       (and semantic-default? (not fallback))
                                       "Semantic search is the only supported engine and cannot be disabled; remove MB_SEMANTIC_SEARCH_ENABLED."

                                       (and fallback semantic-additional?)
                                       (format "To keep semantic search off, set MB_SEARCH_ENGINE=%s and remove semantic from additional-search-engines, then remove MB_SEMANTIC_SEARCH_ENABLED."
                                               (name fallback))

                                       fallback
                                       (format "To keep semantic search off, set MB_SEARCH_ENGINE=%s, then remove MB_SEMANTIC_SEARCH_ENABLED."
                                               (name fallback))

                                       semantic-additional?
                                       "To keep semantic search off, remove semantic from additional-search-engines, then remove MB_SEMANTIC_SEARCH_ENABLED."))
              warning-detail       (when (and enabled? (not semantic-active?))
                                     (if semantic-supported?
                                       "To enable semantic search, set MB_SEARCH_ENGINE=semantic, then remove MB_SEMANTIC_SEARCH_ENABLED."
                                       "Semantic search is not supported by this instance; remove MB_SEMANTIC_SEARCH_ENABLED."))
              msg                  (str base-msg " "
                                        (or error-detail
                                            warning-detail
                                            remove-detail))]
          (if error-detail
            (throw (ex-info msg {:env-var "MB_SEMANTIC_SEARCH_ENABLED"}))
            (log/warn msg)))))))

(defmethod startup/def-startup-validation! ::check-for-deprecated-engine [_]
  (search.engine/warn-in-place-configured!))

(defmethod startup/def-startup-validation! ::check-for-removed-env-vars [_]
  (check-for-removed-env-vars!))

(defn- reset-order
  "The order to reset `engines` in. A forced reset takes the app-DB engine first: its lease is the one the hourly
  reindex holds, and its rebuild costs only database work. A semantic reset replaces the index and re-embeds every
  document, so it runs only once the app-DB reset has gone through."
  [engines]
  (sort-by #(if (= :search.engine/appdb %) 0 1) engines))

(defn- init-index-logic! [opts]
  (search.engine/log-resolution!)
  (when-let [engines (seq (cond-> (search.engine/active-engines)
                            (:force-reset? opts) reset-order))]
    (log/info "Initializing search indexes")
    (tracing/with-span :search "search.init-index" {}
      (lib-be/with-metadata-provider-cache
        ;; If there are multiple indexes, return the peak inserted for each type. In practice, they should all be the same.
        (try
          (let [timer    (u/start-timer)
                outcomes (mapv (fn [engine]
                                 (let [outcome (with-engine-lease engine "initialization"
                                                 #(search.engine/init! engine opts))]
                                   (when (and (:force-reset? opts) (not (:acquired? outcome)))
                                     (throw (ex-info (tru "Another search index rebuild is running. Retry the reset after it finishes.")
                                                     {:engine engine, :type ::index-busy})))
                                   outcome))
                               engines)
                acquired? (some :acquired? outcomes)
                report   (reduce (partial merge-with max)
                                 nil
                                 (keep :result outcomes))
                duration (u/since-ms timer)]
            (if (seq report)
              (do
                (analytics/inc! :metabase-search/index-reindex-ms duration)
                (analytics/observe! :metabase-search/index-reindex-duration-ms duration)
                (doseq [[model cnt] report]
                  (analytics/inc! :metabase-search/index-reindexes {:model model} cnt))
                (log/infof "Index initialized in %.0fms %s" duration (sort-by (comp - val) report))
                report)
              (when acquired?
                (log/info "Found existing search index, and using it."))))
          (catch Exception e
            (report-failure! "initialization" e)
            (throw e)))))))

(defn- reindex-logic! [opts]
  (when-let [engines (seq (search.engine/active-engines))]
    (tracing/with-span :search "search.reindex" {}
      (lib-be/with-metadata-provider-cache
        (try
          (log/info "Reindexing searchable entities")
          (let [timer     (u/start-timer)
                outcomes  (mapv (fn [engine]
                                  (with-engine-lease engine "reindex"
                                    #(search.engine/reindex! engine opts)))
                                engines)
                acquired? (some :acquired? outcomes)
                report    (reduce (partial merge-with max)
                                  nil
                                  (keep :result outcomes))
                duration (u/since-ms timer)]
            (when acquired?
              (analytics/inc! :metabase-search/index-reindex-ms duration)
              (analytics/observe! :metabase-search/index-reindex-duration-ms duration)
              (doseq [[model cnt] report]
                (analytics/inc! :metabase-search/index-reindexes {:model model} cnt))
              (log/infof "Done reindexing in %.0fms %s" duration (sort-by (comp - val) report)))
            {:acquired? acquired?, :report report})
          (catch Exception e
            (report-failure! "reindex" e)
            (throw e)))))))

(defn init-index!
  "Ensure there is an index ready to be populated.
  A contended force-reset request throws `::index-busy`, after resetting only the engines ordered before the busy one
  by [[reset-order]].
  Works in the default remote sync worktree, whichever one the caller works in.
  Then requests the builds of the other worktrees' indexes, see [[search.worktree/request-index-builds!]]."
  [& {:as opts}]
  ;; the indexes hold only the rows of the default worktree
  (mdb/with-default-worktree-scope
    (u/prog1 (init-index-logic! opts)
      (search.worktree/request-index-builds!))))

(defn reindex!
  "Rebuild the search index.
  By default, stages a new index and activates it once populated.
  The active index keeps receiving updates meanwhile.
  With `:in-place? true`, empties and repopulates the active index instead.
  Each engine uses a renewable app-db lease scoped to its engine, index version, and locale.
  Runs asynchronously and returns a future.
  Runs synchronously and returns a delivered promise if `:async?` is false or [[search.ingestion/*force-sync*]] is true.
  Works in the default remote sync worktree, whichever one the caller works in.
  Then, unless another rebuild held every engine's lease, requests the builds of the other worktrees' indexes, see
  [[search.worktree/request-index-builds!]]."
  [& {:keys [async?] :or {async? true} :as opts}]
  ;; the indexes hold only the rows of the default worktree
  (let [f #(mdb/with-default-worktree-scope
             (let [{:keys [acquired? report]} (reindex-logic! opts)]
               ;; A caller that lost every lease to a running rebuild leaves the worktrees to that rebuild.
               (when acquired?
                 (search.worktree/request-index-builds! {:rebuild? true}))
               report))]
    (if (or search.ingestion/*force-sync* (not async?))
      (doto (promise) (deliver (f)))
      (future (f)))))

(defn reset-tracking!
  "Stop tracking the current indexes. Used when resetting the appdb."
  []
  (when (supports-index?)
    (doseq [e (search.engine/active-engines)]
      (search.engine/reset-tracking! e))))

(defn sync-from-restored-db!
  "Reconcile all search engine state with the current database.
   Use after snapshot restore instead of reindex! to avoid redundant work."
  []
  (when (supports-index?)
    (doseq [e (search.engine/active-engines)]
      (search.engine/sync-from-restored-db! e))))

(defn- hook-selectors
  "The `[search-model where-clause]` pairs that `instances` feed, without conditions that can never match.
  With `always?` false, an instance contributes only to hooks whose indexed fields its changes touch."
  [instances always?]
  (into #{}
        (comp (mapcat #(search.spec/search-models-to-update % always?))
              (remove (comp search.util/impossible-condition? second)))
        instances))

(defn- enqueue-hook-selectors!
  "Queue the [[hook-selectors]] of `instances` for ingestion, when the index is supported."
  [instances always?]
  (when (supports-index?)
    (when-let [updates (seq (hook-selectors instances always?))]
      (search.ingestion/ingest-maybe-async! updates))))

(defn update!
  "Given a new or updated instance, put all the corresponding search entries if needed in the queue."
  [instance & [always?]]
  (enqueue-hook-selectors! [instance] always?))

;; Steps run on the committing thread while its connection is still checked out, so each one only queues work.
;; Without an ingestion worker the queued work runs at once, which is the synchronous DB I/O that
;; `mdb/do-after-commit` warns against.
;; There is no worker under `*force-sync*`, nor on a node whose first indexed engine was turned on after startup,
;; because the worker starts only at boot.
(defn after-commit!
  "Run each of `steps` in order once the enclosing transaction commits; a rollback discards them.
  A step that throws is logged, naming the work by `description`, and the steps after it still run.
  An interrupt stops the remaining steps.
  The steps run in the remote sync worktree scope of this call, which an outer transaction can outlive."
  [description & steps]
  (let [scope (mdb/worktree-scope)]
    (mdb/do-after-commit
     (fn []
       (mdb/do-with-worktree-scope
        scope
        (fn []
          (reduce (fn [_ step]
                    (try
                      (step)
                      nil
                      ;; Later steps are skipped: on an interrupted thread their queries fail at once and log a second
                      ;; error.
                      (catch InterruptedException e
                        (.interrupt (Thread/currentThread))
                        (log/errorf e "Interrupted; skipping the rest of the search-index handoff: %s" description)
                        (reduced nil))
                      (catch Throwable e
                        (log/errorf e "Failed search-index handoff: %s" description))))
                  nil
                  steps)))))))

;; Ingestion re-derives what these messages name, and purges a document named by its own id once its row is gone.
(defn update-changed!
  "Enqueue re-indexing derived from the updated `instances`, each only for the hooks its changes touch."
  [instances]
  (enqueue-hook-selectors! instances false))

(defn reindex-collection-subtrees!
  "Enqueue the re-indexing of the Collections under the moved `collections`, each with its `:id` and new `:location`,
  and of the documents in those Collections."
  [collections]
  (when (supports-index?)
    (when-let [updates (seq (for [collection collections
                                  :let [pattern (str (collection/children-location collection) "%")]
                                  [search-model column] (search.spec/collection-location-columns)]
                              [search-model [:like column pattern]]))]
      (search.ingestion/ingest-maybe-async! updates))))

(defn bulk-update!
  "Enqueue re-indexing derived from `instances` unconditionally, e.g. the pre-images of deleted rows."
  [instances]
  (enqueue-hook-selectors! instances true))

(defn reindex-documents!
  "Enqueue the re-indexing of the documents of `search-models`, a set of search model names, that `instances` feed,
  whatever changed."
  [instances search-models]
  (when (supports-index?)
    (when-let [updates (seq (filter (comp search-models first) (hook-selectors instances true)))]
      (search.ingestion/ingest-maybe-async! updates))))

(defn feeds-documents?
  "Whether [[bulk-update!]] would enqueue anything for `instances`, which a superseded moderation review, for one, does
  not, since the hook it would trigger requires `most_recent`."
  [instances]
  (boolean (seq (hook-selectors instances true))))

(defn- cascading-selectors
  "Hook selectors for `instances` naming documents ingestion could not purge on its own, by search-model."
  [instances]
  (->> (hook-selectors instances true)
       (remove (comp search.ingestion/purgeable-selector? second))
       (u/group-by first second)))

;; Ingestion recovers a document id only from a `:this.id` selector, so anything reached through a join on another
;; column, or keyed by a compound id, has to be enumerated while it still exists.
;; TODO (Chris 2026-11-05) -- collapse same-shape `[:= v col]` selectors into one `[:in col vs]` per column. A wide
;; delete ORs one selector per row into this query, inside the caller's transaction.
(defn cascading-documents
  "Document ids that `instances` feed which would become unpurgeable once those rows are gone, by search-model.
  Resolve this before the delete and hand the result to [[reconcile-cascading-documents!]] after it commits.
  A search-model whose enumeration fails, or reaches past the enumeration ceiling, is logged and left out."
  [instances]
  (when (supports-index?)
    (not-empty
     (u/for-map [[search-model selectors] (cascading-selectors instances)
                 :let  [ids (try
                              (search.ingestion/doc-ids search-model (into [:or] selectors))
                              ;; The id query runs in its own nested transaction, so a failure leaves the
                              ;; caller's usable; see [[search.db/spec-index-doc-ids-reducible]].
                              ;; Skipping is ours to decide, but the caller's interrupt is not ours to clear.
                              (catch InterruptedException e
                                (.interrupt (Thread/currentThread))
                                (log/errorf e "Interrupted; skipping cascade enumeration for %s" search-model)
                                nil)
                              (catch Exception e
                                (log/errorf e "Skipping cascade enumeration for %s" search-model)
                                nil))]
                 :when (seq ids)]
       [search-model ids]))))

(defn- document-count
  [cascading]
  (transduce (map count) + 0 (vals cascading)))

;; A delete issued in batches, such as a Database's cards, would otherwise hold one ceiling's worth of ids per batch
;; until it commits.
(defn add-cascading-documents
  "Merge what [[cascading-documents]] enumerates for `instances` into `cascading`, an earlier result or nil.
  Once `cascading` holds [[search.ingestion/max-enumerated-documents]] documents, `instances` are not enumerated, and
  the documents they cascade to are left to the reindex.
  The batch that reaches the ceiling is kept whole, so the result can pass it by up to one batch's worth."
  [cascading instances]
  (if (<= search.ingestion/max-enumerated-documents (document-count cascading))
    cascading
    (let [merged (merge-with into cascading (cascading-documents instances))]
      (when (<= search.ingestion/max-enumerated-documents (document-count merged))
        (log/warnf "Cascade enumeration reached %d documents; later batches' cascades are left to the reindex"
                   search.ingestion/max-enumerated-documents))
      merged)))

(defn reconcile-cascading-documents!
  "Queue a check of the documents [[cascading-documents]] enumerated, now that the statement has run.
  The ingestion worker re-derives the ones that still resolve and removes the rest, one search-model per message;
  see [[search.ingestion/reconcile]]."
  [cascading]
  (when (and (seq cascading) (supports-index?))
    (search.ingestion/ingest-maybe-async!
     (for [[search-model ids] cascading]
       (search.ingestion/reconcile search-model ids)))))

(defn delete!
  "Queue removal of a model's corresponding search entries after all earlier re-index messages.
  Runs at once when ingestion is synchronous."
  [model ids]
  (when (supports-index?)
    (search.ingestion/ingest-maybe-async!
     (for [search-model (->> (vals (search.spec/specifications))
                             (filter (comp #{model} :model))
                             (map :name))]
       (search.ingestion/tombstone search-model ids)))))
