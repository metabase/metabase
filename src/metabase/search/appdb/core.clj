(ns metabase.search.appdb.core
  (:require
   [clojure.core.memoize :as memoize]
   [clojure.string :as str]
   [environ.core :as env]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.collections.curation :as collections.curation]
   [metabase.config.core :as config]
   [metabase.events.core :as events]
   [metabase.global-system.system :as system]
   [metabase.models.interface :as mi]
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.query :as appdb.query]
   [metabase.search.appdb.scoring :as search.scoring]
   [metabase.search.appdb.specialization.postgres :as specialization.postgres]
   [metabase.search.config :as search.config]
   [metabase.search.db :as search.db]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.filter :as search.filter]
   [metabase.search.hierarchy :as search.hierarchy]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.instrumentation :as search.instrumentation]
   [metabase.search.lease :as search.lease]
   [metabase.search.scoring :as scoring]
   [metabase.search.util :as search.util]
   [metabase.search.worktree :as search.worktree]
   [metabase.settings.core :as setting]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.quick-task :as quick-task]
   [methodical.core :as methodical])
  (:import
   (java.time OffsetDateTime)
   (java.util.concurrent
    ArrayBlockingQueue
    ExecutorService
    RejectedExecutionException
    RejectedExecutionHandler
    ThreadPoolExecutor
    TimeUnit)))

;; Register the multimethods for each specialization
(comment
  specialization.postgres/keep-me)

(set! *warn-on-reflection* true)

;; Make sure the legacy cookies still work.
(search.hierarchy/derive! :search.engine/fulltext :search.engine/appdb)

(def supported-db?
  "All the databases which we have implemented fulltext search for."
  #{:h2 :mysql :postgres})

(defmethod search.engine/supported-engine? :search.engine/appdb [_]
  (supported-db? (mdb/db-type)))

(defn- parse-datetime [s]
  (when s (OffsetDateTime/parse s)))

(defn- rehydrate [weights active-scorers index-row]
  (-> (json/decode+kw (:legacy_input index-row))
      search.util/collapse-id
      (assoc
       ;; this relies on the corresponding scorer, which is not great coupling.
       ;; ideally we would make per-user computed attributes part of the spec itself.
       :bookmark   (pos? (:bookmarked index-row 0))
       :curated    (collections.curation/as-bool (:is_curated index-row))
       :score      (:total_score index-row 1)
       :all-scores (search.scoring/all-scores weights active-scorers index-row))
      ;; internal permission signal (published tables) — never surfaced in API responses
      (dissoc :is_published)
      (update :created_at parse-datetime)
      (update :updated_at parse-datetime)
      (update :last_edited_at parse-datetime)))

(defn- view-count-percentiles*
  "The `p-value` percentile of the view counts of each model in the index `table`."
  [table p-value]
  (u/for-map [{:keys [model vcp]} (search.db/view-count-percentile-rows table p-value)]
    [model vcp]))

(def ^{:private true
       :arglists '([table p-value])}
  view-count-percentiles
  (if config/is-prod?
    (memoize/ttl view-count-percentiles*
                 :ttl/threshold (u/hours->ms 1))
    view-count-percentiles*))

(defn- query-index
  "The results of `search-ctx` from the index `table`, best first, kept to the rows `restriction` admits when given.
  View counts score against their percentiles in the index `percentiles-table`, `table` unless given."
  [table {:keys [search-string] :as search-ctx} & [restriction percentiles-table]]
  (let [weights     (search.config/weights search-ctx)
        percentiles (when-not (scoring/no-scoring-required? search-ctx)
                      (view-count-percentiles (or percentiles-table table) search.config/view-count-scaling-percentile))
        scorers     (search.scoring/scorers search-ctx percentiles)]
    (->> (search.instrumentation/with-stage search-ctx :query
           #(search.db/scored-search-rows table search-ctx search-string scorers
                                          (collections.curation/official-signals) restriction))
         (map (partial rehydrate weights (keys scorers))))))

(defn- shared-documents-clause
  "A WHERE clause over the default worktree's index, read in a remote sync worktree other than the default one: its
  documents of Databases, and of the Tables that are not the worktree's own, see [[search.db/own-table-ids]]."
  []
  ;; By ownership, not by the documents the worktree's index holds: a Table that the worktree's own settings hide has
  ;; no document there, and must not show the default worktree's.
  ;; Compared as integers, which the statement holds as literals, so no number of them exceeds the parameter limit.
  (let [own (search.db/own-table-ids (mdb/worktree-id))]
    [:or
     [:= :search_index.model "database"]
     (cond-> [:and [:= :search_index.model "table"]]
       (seq own) (conj [:not-in (mi/->integer :search_index.model_id) (vec (sort own))]))]))

(defn- result-order
  "A key that sorts results as [[search.scoring/order-by-score]] sorts index rows: by descending score, then ascending
  model and textual model ID."
  [{:keys [score model id]}]
  [(- score) model (str id)])

(defn- merge-by-score
  "The results of `xs` and `ys`, each in [[search.scoring/order-by-score]] order, merged in that order."
  [xs ys]
  (lazy-seq
   (cond
     (empty? xs) ys
     (empty? ys) xs
     :else       (let [[x & more-xs] xs
                       [y & more-ys] ys]
                   (if (neg? (compare (result-order y) (result-order x)))
                     (cons y (merge-by-score xs more-ys))
                     (cons x (merge-by-score more-xs ys)))))))

(defn- from-main-table
  "The result of `f` called with the default worktree's active index table, in this thread's remote sync worktree.
  When another node has dropped the tracked table meanwhile, calls `f` again with the table that a sync finds, see
  [[search.index/do-with-active-table]].
  When the default worktree has no active index table, throws an ex-info with `:search/index-not-found?` in its
  ex-data, as a search in the default worktree does, rather than leave out the documents every worktree shares.
  In prod it then also starts a late initialization of the default worktree's index."
  [f]
  (let [worktree-id (mdb/worktree-id)]
    (mdb/with-default-worktree-scope
      (search.index/do-with-active-table
       (fn [main-table]
         (mdb/with-worktree-scope worktree-id
           ;; realized here, where a dropped table's error can be caught
           (doall (f main-table))))))))

(defn- worktree-results
  "The results of `search-ctx` in a remote sync worktree other than the default one, from the worktree's index, which
  holds its own documents, and from the default worktree's index, for its documents that every worktree shares."
  [search-ctx]
  ;; Each query would otherwise score recency against the database's time when it runs, and the two run apart, so the
  ;; later one would score every document a little lower.
  (let [search-ctx (assoc search-ctx :scored-at (t/offset-date-time))
        shared     (shared-documents-clause)]
    (search.index/do-with-active-table
     (fn [worktree-table]
       (from-main-table
        (fn [main-table]
          ;; Relevance scores do not depend on the rest of an index on Postgres, and both indexes score view counts
          ;; against main's percentiles, whose index holds every shared document, so the two merge by score.
          ;; On MySQL relevance depends on each index's corpus, so the merged order is approximate there.
          (merge-by-score (query-index worktree-table search-ctx nil main-table)
                          (query-index main-table search-ctx shared))))))))

(defn- results
  [{:keys [search-string] :as search-ctx}]
  (tracing/with-span :search "search.appdb.query" {:search/query-length (count search-string)}
    (when (setting/string->boolean (:mb-experimental-search-block-on-queue env/env))
      (when-not (search.ingestion/await-pending-updates! 2000)
        (log/warn "Returning search results before pending index updates finished.")))
    (if (mdb/non-default-worktree?)
      (worktree-results search-ctx)
      (search.index/do-with-active-table #(query-index % search-ctx)))))

(defmethod search.engine/results :search.engine/appdb
  [search-ctx]
  (results search-ctx))

(defmethod search.engine/model-set :search.engine/appdb
  [search-ctx]
  ;; We ignore any current models filter
  (let [unfiltered-context (assoc search-ctx :models search.config/all-models)
        applicable-models  (search.filter/search-context->applicable-models unfiltered-context)
        search-ctx         (assoc search-ctx :models (set applicable-models))]
    (if-let [index-table (search.index/existing-active-table)]
      (into #{}
            (map :model)
            (concat (search.db/distinct-model-rows index-table search-ctx nil)
                    (when (mdb/non-default-worktree?)
                      (let [shared (shared-documents-clause)]
                        (from-main-table #(search.db/distinct-model-rows % search-ctx shared))))))
      #{})))

(defn- row-present?
  [index-table search-ctx search-string model id layer-count]
  (some? (search.db/search-index-probe-row index-table search-ctx search-string model id layer-count)))

(defn- first-excluding-layer
  "Apply the structural + permission `metabase.search.appdb.query/filter-layers` cumulatively to the row-restricted,
  text-free query. Returns the label of the first layer after which the row disappears, or nil if it survives all
  layers."
  [index-table search-ctx model id]
  (->> (appdb.query/filter-layer-labels search-ctx)
       (map-indexed (fn [i label] [(inc i) label]))
       (some (fn [[layer-count label]]
               (when-not (row-present? index-table search-ctx nil model id layer-count)
                 label)))))

(defn- shared-document?
  "Whether a search in a remote sync worktree other than the default one reads the `model` document with `id` from the
  default worktree's index, see [[shared-documents-clause]]."
  [model id]
  (or (= "database" model)
      (and (= "table" model)
           (not (contains? (search.db/own-table-ids (mdb/worktree-id)) (parse-long (str id)))))))

(defn- appdb-diagnose
  [search-ctx model id]
  (let [active (if (and (mdb/non-default-worktree?) (shared-document? model id))
                 (mdb/with-default-worktree-scope (search.index/existing-active-table))
                 (search.index/existing-active-table))]
    (if (nil? active)
      {:type :missing-from-index :details {:reason :no-active-index}}
      (let [index-row (search.db/index-row active model (str id))]
        (cond
          (nil? index-row)
          {:type :missing-from-index :details {:active-table active}}

          ;; Perms-first invariant from `search.engine/diagnose`: an access denial is reported ahead of any query
          ;; filter. The post-query permission check runs first since it can deny rows the SQL layers admit
          ;; (model-specific write restrictions, table query perms, …). For read-checked models, a collection/table
          ;; denial may be reported as the generic `:permissions` instead of the more specific SQL-layer label.
          ;; Inside `first-excluding-layer` the SQL permission layers (collection/table) likewise precede the
          ;; structural filter clauses (including `:models`).
          :else
          (if-not (search.impl/check-result-permissions search-ctx (rehydrate {} [] index-row))
            {:type :filtered :details {:excluded-by :permissions}}
            (if-let [layer (first-excluding-layer active search-ctx model id)]
              {:type :filtered :details {:excluded-by layer}}
              (let [search-string (:search-string search-ctx)]
                (if (and (not (str/blank? search-string))
                         (not (row-present? active search-ctx search-string model id nil)))
                  {:type    :not-matching
                   :details {:search-string search-string :search-native-query (boolean (:search-native-query search-ctx))}}
                  {:type :candidate :details {:search-string search-string}})))))))))

(defmethod search.engine/diagnose :search.engine/appdb
  [search-ctx model id]
  (appdb-diagnose search-ctx model id))

(defn- populate-index! [rebuild failure-policy]
  (binding [search.ingestion/*fail-on-error* failure-policy]
    (let [build-failures (volatile! 0)]
      (search.index/index-docs! :search/reindexing (search.ingestion/searchable-documents build-failures)
                                rebuild build-failures))))

(defmethod search.engine/init! :search.engine/appdb
  [_ {:keys [force-reset? re-populate?] :as opts}]
  (let [index-created (search.index/when-index-created)]
    (cond
      (and index-created (< 3 (t/time-between (t/instant index-created) (t/instant) :days)))
      (do
        (log/info "Forcing early reindex because existing index is old")
        (search.engine/reindex! :search.engine/appdb {}))

      (search.lease/leased?)
      (when (or force-reset? re-populate? (not (search.index/reusable?)))
        (search.engine/reindex! :search.engine/appdb {}))

      :else
      (let [since    (search.db/current-timestamp)
            created? (search.index/ensure-ready! opts)]
        (when created?
          ;; A reset may have orphaned the pending table it replaced. Drop it before populating, so a node still
          ;; writing to it finds it gone.
          (search.index/delete-obsolete-tables!))
        (when (or created? re-populate? (not (search.index/active-index-complete?)))
          (log/info "Populating index")
          ;; Every production caller holds a lease, so only tests and `dev.search-perf` get here.
          ;; Skip a batch that can never be written, so the later batches are indexed and completion is recorded; the
          ;; skipped-batch counter reports the gap. Aborting would leave search querying a partly filled active table,
          ;; and each later initialization would retry and stop at the same batch.
          (let [rebuild (search.index/rebuild-context (search.index/active-table) since)]
            (search.index/invalidate-completion! rebuild)
            (when-not created?
              (search.index/clear-active-table! (:table rebuild)))
            (u/prog1 (populate-index! rebuild :except-writes)
              (search.index/complete-rebuild! rebuild))))))))

(defmethod search.engine/indexes-worktree? :search.engine/appdb [_]
  (search.index/tracks-a-table?))

(defmethod search.engine/serves-worktree? :search.engine/appdb [_]
  ;; the same lookup as a search makes, so a search does not start on an index of the previous locale
  (some? (search.index/existing-active-table)))

(defmethod search.engine/sync-worktree-tracking! :search.engine/appdb [_]
  (search.index/sync-tracking-atoms!)
  nil)

(defmethod search.engine/build-worktree-index! :search.engine/appdb [_]
  ;; A pending table that a failed build left can hold documents deleted since, which nothing would remove, as when the
  ;; site locale changed back meanwhile. The build lock keeps other builds from using it.
  (search.index/discard-pending!)
  ;; The table becomes active only once it holds every document, so a search never reads a partial index.
  (let [since (search.db/current-timestamp)
        table (or (search.index/maybe-create-pending!)
                  (throw (ex-info "Could not create a pending worktree search index"
                                  {:worktree-id (mdb/worktree-id)})))]
    (u/prog1 (populate-index! (search.index/rebuild-context table since) nil)
      (when-not (search.index/activate-table!)
        (throw (ex-info "Could not activate the worktree search index" {:worktree-id (mdb/worktree-id)}))))))

(defmethod search.engine/sync-from-restored-db! :search.engine/appdb [_]
  (search.index/sync-from-restored-db!))

(defmethod search.engine/reindex! :search.engine/appdb
  [_ {:keys [in-place?]}]
  (try
    (when-not (and (search.lease/leased?) (not in-place?))
      (search.index/ensure-ready!))
    (let [since (search.db/current-timestamp)
          table (if in-place?
                  (search.index/active-table)
                  (search.index/maybe-create-pending!))
          ;; With no index to serve searches meanwhile, activate the table before filling it, so that they return what
          ;; is indexed so far instead of failing. A failed build leaves the partial index active, with no completion
          ;; time, and later rebuilds replace it once they are full.
          activate-first? (and (not in-place?)
                               (not (search.index/exists? (search.index/active-table))))]
      (when-not table
        (throw (ex-info "No destination for search rebuild" {})))
      (when (and activate-first? (not (search.index/activate-table!)))
        (throw (ex-info "Search rebuild destination could not be activated" {:table table})))
      ;; A reset, or the fresh pending table a leased rebuild always creates, orphans the pending table it replaced.
      ;; Drop it before populating, so a node still writing to it finds it gone.
      (search.index/delete-obsolete-tables!)
      (let [rebuild (search.index/rebuild-context table since)]
        (when in-place?
          (search.index/invalidate-completion! rebuild)
          (search.index/clear-active-table! table))
        (u/prog1 (populate-index! rebuild true)
          (when activate-first?
            ;; its activation analyzed an empty table
            (search.index/analyze-table! table))
          (if (or in-place? activate-first?)
            (search.index/complete-rebuild! rebuild)
            (when-not (search.index/activate-table! rebuild)
              (throw (ex-info "Search rebuild destination could not be activated" {:rebuild rebuild}))))
          (search.deadline/committed!)
          (when-not in-place?
            (search.index/delete-obsolete-tables!)))))
    (catch Throwable e
      (if (search.lease/expected-abort? e)
        (log/infof "App-db reindex stopped safely: %s" (ex-message e))
        (log/errorf "Error during reindexing: %s" (ex-message e)))
      (throw e))))

(defn- new-locale-reindex-executor
  ^ExecutorService []
  ;; Capacity-1 queue coalesces rapid site-locale writes into at most one follow-up run without a separate queued flag
  ;; that could stay stuck if a task never gets to run.
  (ThreadPoolExecutor.
   1 1 0 TimeUnit/MILLISECONDS
   (ArrayBlockingQueue. 1)
   (u/thread-factory "search-locale-reindex-%d")
   (reify RejectedExecutionHandler
     (rejectedExecution [_ r executor]
       (when (.isShutdown executor)
         (throw (RejectedExecutionException. (str "Task " r " rejected from " executor))))))))

(def ^:private locale-reindex-executor-component
  (system/mutable-component-handle ::locale-reindex-executor (constantly nil)))

(defn- locale-reindex-executor
  ^ExecutorService []
  (system/ensure-started! locale-reindex-executor-component
                          new-locale-reindex-executor
                          #(.shutdownNow ^ExecutorService %)))

(def ^:private locale-reindex-retry-ms
  "How often a locale-change reindex tries again while another rebuild is in its way."
  5000)

(defn- reindex-after-running-rebuild!
  "Rebuild the index under the lease, once any rebuild that is already running in the current site locale has ended.
  Skips the rebuild if the one it waited for left a complete index."
  []
  ;; The running rebuild may be one that [[search.index/discard-locale-indexes!]] has doomed: it has lost its lease but
  ;; still runs in this process, or it took the lease on another node just before its metadata was deleted. Skipping
  ;; would then leave no index at all, so wait for it.
  (loop [waited? false]
    ;; Read the coordinate again on each try, since the site locale can change during the wait.
    (let [{:keys [acquired?]} (search.lease/do-with-lease
                               (search.lease/coordinates :search.engine/appdb)
                               #(when-not (and waited? (search.index/reusable?))
                                  (search.engine/reindex! :search.engine/appdb {}))
                               {:wait? false})]
      (when-not acquired?
        (when-not waited?
          (log/info "Waiting for a running rebuild to end before reindexing appdb search for the new site locale"))
        (Thread/sleep (long locale-reindex-retry-ms))
        (recur true)))))

(defn- run-locale-reindex! []
  (log/info "Reindexing appdb index because the site locale changed.")
  ;; the index holds the default worktree's rows, whichever worktree the admin works in
  (mdb/with-default-worktree-scope
    ;; Forced-synchronous runs skip the lease for the same reason [[metabase.search.core]]'s engine wrapper does: they
    ;; are single-process test scenarios, and leases refuse to be acquired inside a transaction.
    (if search.ingestion/*force-sync*
      (search.engine/reindex! :search.engine/appdb {})
      (reindex-after-running-rebuild!))
    ;; A build that is already running may be for the previous locale, so queue another.
    (search.worktree/request-index-builds! {:rebuild? true})))

(defn- request-locale-reindex! []
  (try
    (quick-task/submit-task-on!
     (locale-reindex-executor)
     {:timeout-ms Long/MAX_VALUE}
     (fn []
       (try
         (run-locale-reindex!)
         (catch InterruptedException _
           (.interrupt (Thread/currentThread)))
         (catch Throwable e
           (when-not (search.lease/expected-abort? e)
             (log/error e "Failed to reindex appdb search after site locale change"))))))
    (catch Exception e
      (log/error e "Failed to submit appdb search locale-change reindex")
      nil)))

(events/derive! :event/setting-update ::settings-changed-event)

(methodical/defmethod events/publish-event! ::settings-changed-event
  [_topic {{setting :key, :keys [previous-value new-value]} :details}]
  ;; Metadata is keyed by locale even on databases whose tokenization does not change with it.
  (when (and (= :site-locale setting)
             (not search.ingestion/*disable-updates*)
             (supported-db? (mdb/db-type)))
    ;; Not left to the rebuild, which runs later: until it finished, searches would read an index that missed writes.
    (when (not= previous-value new-value)
      (search.index/discard-locale-indexes!))
    (if search.ingestion/*force-sync*
      (run-locale-reindex!)
      ;; The event fires inside the settings transaction, whose dynamic bindings a background worker must not inherit.
      (mdb/do-after-commit request-locale-reindex!))))
