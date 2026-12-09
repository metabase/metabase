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
   [metabase.search.appdb.index :as search.index]
   [metabase.search.appdb.query :as appdb.query]
   [metabase.search.appdb.scoring :as search.scoring]
   [metabase.search.appdb.specialization.postgres :as specialization.postgres]
   [metabase.search.config :as search.config]
   [metabase.search.db :as search.db]
   [metabase.search.deadline :as deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.filter :as search.filter]
   [metabase.search.hierarchy :as search.hierarchy]
   [metabase.search.impl :as search.impl]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.search.instrumentation :as search.instrumentation]
   [metabase.search.lease :as search.lease]
   [metabase.search.scoring :as scoring]
   [metabase.search.util :as search.util]
   [metabase.settings.core :as setting]
   [metabase.tracing.core :as tracing]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [methodical.core :as methodical])
  (:import
   (java.time OffsetDateTime)))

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

(defn- with-appdb-lease
  "Run `thunk` if the appdb reindex lease can be acquired immediately."
  [operation thunk]
  ;; A busy lease means the index is already being built. Forced-synchronous runs skip the lease for
  ;; the same reason [[metabase.search.core]]'s engine wrapper does: they are single-process test
  ;; scenarios, and leases refuse to be acquired inside a transaction.
  (if search.ingestion/*force-sync*
    (thunk)
    (let [{:keys [acquired? result]}
          (search.lease/do-with-lease (search.lease/coordinates :search.engine/appdb) thunk {:wait? false})]
      (if acquired?
        result
        (log/infof "Skipping appdb search %s; a rebuild is already running" operation)))))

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
  [p-value]
  (into {} (for [{:keys [model vcp]} (search.db/view-count-percentile-rows (search.index/active-table) p-value)]
             [model vcp])))

(def ^{:private true
       :arglists '([p-value])}
  view-count-percentiles
  (if config/is-prod?
    (memoize/ttl view-count-percentiles*
                 :ttl/threshold (u/hours->ms 1))
    view-count-percentiles*))

(defn- query-index
  [table {:keys [search-string] :as search-ctx}]
  (let [weights     (search.config/weights search-ctx)
        percentiles (when-not (scoring/no-scoring-required? search-ctx)
                      (view-count-percentiles search.config/view-count-scaling-percentile))
        scorers     (search.scoring/scorers search-ctx percentiles)]
    (->> (search.instrumentation/with-stage search-ctx :query
           #(search.db/scored-search-rows table search-ctx search-string scorers
                                          (collections.curation/official-signals)))
         (map (partial rehydrate weights (keys scorers))))))

(defn- results
  [{:keys [search-string] :as search-ctx}]
  (tracing/with-span :search "search.appdb.query" {:search/query-length (count search-string)}
    (when (setting/string->boolean (:mb-experimental-search-block-on-queue env/env))
      (when-not (search.ingestion/await-pending-updates! 2000)
        (log/warn "Returning search results before pending index updates finished.")))
    (search.index/do-with-active-table #(query-index % search-ctx))))

(defmethod search.engine/results :search.engine/appdb
  [search-ctx]
  (results search-ctx))

(defmethod search.engine/model-set :search.engine/appdb
  [search-ctx]
  ;; We ignore any current models filter
  (let [unfiltered-context (assoc search-ctx :models search.config/all-models)
        applicable-models  (search.filter/search-context->applicable-models unfiltered-context)
        search-ctx         (assoc search-ctx :models (set applicable-models))]
    (if-let [index-table (search.index/active-table)]
      (into #{} (map :model) (search.db/distinct-model-rows index-table search-ctx))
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

(defn- appdb-diagnose
  [search-ctx model id]
  (let [active (search.index/active-table)]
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
    (search.index/index-docs! :search/reindexing (search.ingestion/searchable-documents) rebuild)))

(defmethod search.engine/init! :search.engine/appdb
  [_ {:keys [force-reset? re-populate?] :as opts}]
  (let [index-created (search.index/when-index-created)]
    (cond
      (and index-created (< 3 (t/time-between (t/instant index-created) (t/instant) :days)))
      (do
        (log/info "Forcing early reindex because existing index is old")
        (search.engine/reindex! :search.engine/appdb {}))

      (search.lease/leased?)
      (when (or force-reset? re-populate?
                (not (search.index/exists? (search.index/active-table)))
                (not (search.index/active-index-complete?)))
        (search.engine/reindex! :search.engine/appdb {}))

      :else
      (let [created? (search.index/ensure-ready! opts)]
        (when created?
          ;; A reset may have orphaned the pending table it replaced. Drop it before populating, so a node still
          ;; writing to it finds it gone.
          (search.index/delete-obsolete-tables!))
        (when (or created? re-populate? (not (search.index/active-index-complete?)))
          (log/info "Populating index")
          ;; Skip a batch that can never be written, so the later batches are indexed and completion is recorded; the
          ;; skipped-batch counter reports the gap. Aborting would leave search querying a partly filled active table,
          ;; and each later initialization would retry and stop at the same batch.
          (let [rebuild (search.index/rebuild-context (search.index/active-table))]
            (search.index/invalidate-completion! rebuild)
            (when-not created?
              (search.index/clear-active-table! (:table rebuild)))
            (u/prog1 (populate-index! rebuild :except-writes)
              (search.index/complete-rebuild! rebuild)
              (deadline/committed!))))))))

(defmethod search.engine/sync-from-restored-db! :search.engine/appdb [_]
  (search.index/sync-from-restored-db!))

(defmethod search.engine/reindex! :search.engine/appdb
  [_ {:keys [in-place?]}]
  (try
    (when-not (and (search.lease/leased?) (not in-place?))
      (search.index/ensure-ready!))
    (let [table (if in-place?
                  (search.index/active-table)
                  (search.index/maybe-create-pending!))]
      (when-not table
        (throw (ex-info "No destination for search rebuild" {})))
      ;; A reset, or the fresh pending table a leased rebuild always creates, orphans the pending table it replaced.
      ;; Drop it before populating, so a node still writing to it finds it gone.
      (search.index/delete-obsolete-tables!)
      (let [rebuild (search.index/rebuild-context table)]
        (when in-place?
          (search.index/invalidate-completion! rebuild)
          (search.index/clear-active-table! table))
        (u/prog1 (populate-index! rebuild true)
          (if in-place?
            (do (search.index/complete-rebuild! rebuild)
                (deadline/committed!))
            (do
              (when-not (search.index/activate-table! rebuild)
                (throw (ex-info "Search rebuild destination could not be activated" {:rebuild rebuild})))
              (deadline/committed!)
              (search.index/delete-obsolete-tables!))))))
    (catch Throwable e
      (if (search.lease/expected-abort? e)
        (log/infof "App-db reindex stopped safely: %s" (ex-message e))
        (log/errorf "Error during reindexing: %s" (ex-message e)))
      (throw e))))

(events/derive! :event/setting-update ::settings-changed-event)

(methodical/defmethod events/publish-event! ::settings-changed-event
  [_topic event]
  ;; The index metadata is keyed by locale, so MySQL needs the new locale's index too, though its words don't change.
  (when (and (= :site-locale (-> event :details :key)) (contains? #{:mysql :postgres} (mdb/db-type)))
    (let [reindex! (fn []
                     (log/info "Reindexing appdb index because the site locale changed.")
                     ;; the index holds the default worktree's rows, whichever worktree the admin works in
                     (mdb/with-default-worktree-scope
                       (with-appdb-lease "locale-change reindex"
                         (fn [] (search.engine/reindex! :search.engine/appdb {})))))]
      (if search.ingestion/*force-sync*
        (reindex!)
        ;; The event fires inside the settings transaction, whose dynamic bindings a future would inherit.
        (mdb/do-after-commit #(future (reindex!)))))))
