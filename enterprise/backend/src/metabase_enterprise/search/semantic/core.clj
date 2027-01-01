(ns metabase-enterprise.search.semantic.core
  "Enterprise implementations of semantic search core functions using defenterprise."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.search.semantic.dlq :as semantic.dlq]
   [metabase-enterprise.search.semantic.embedders]
   [metabase-enterprise.search.semantic.embedding :as semantic.embedding]
   [metabase-enterprise.search.semantic.env :as semantic.env]
   [metabase-enterprise.search.semantic.index-metadata :as semantic.index-metadata]
   [metabase-enterprise.search.semantic.pgvector-api :as semantic.pgvector-api]
   [metabase-enterprise.search.semantic.repair :as semantic.repair]
   [metabase-enterprise.search.semantic.settings :as semantic.settings]
   [metabase-enterprise.search.semantic.util :as semantic.util]
   [metabase.analytics-interface.core :as analytics]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.search.config :as search.config]
   [metabase.search.engine :as search.engine]
   [metabase.tracing.core :as tracing]
   [metabase.util.log :as log]
   [next.jdbc :as jdbc]
   [next.jdbc.result-set :as jdbc.rs]
   [potemkin :as p]
   [toucan2.realize :as t2.realize]))

;; import-vars requires full namespace symbols, so it can't use the alias
#_{:clj-kondo/ignore [:aliased-namespace-symbol]}
(p/import-vars
 [metabase-enterprise.search.semantic.embedders
  active-embedding-model
  search-index-embedder]
 [metabase-enterprise.search.semantic.embedding
  get-embeddings-batch])

(defn- fallback-engine []
  (search.engine/fallback-engine :search.engine/semantic))

(defn- fallback-results [ctx fallback]
  (search.engine/results (assoc ctx :search-engine fallback, :telemetry-engine :search.engine/semantic)))

(defn- mark-truncated
  "`results`, marked as cut short by a limit when `truncated?`; see [[search.engine/results]]."
  [results truncated?]
  (cond-> results
    truncated? (vary-meta assoc ::search.engine/truncated? true)))

(defn- index-active? [pgvector index-metadata]
  (boolean (semantic.index-metadata/get-active-index-state pgvector index-metadata)))

(defn- capture-repair-snapshot-at [pgvector]
  (:snapshot_at (jdbc/execute-one! pgvector ["SELECT clock_timestamp() AS snapshot_at"]
                                   {:builder-fn jdbc.rs/as-unqualified-lower-maps})))

(defenterprise supported?
  "Enterprise implementation of semantic search engine support check."
  :feature :semantic-search
  []
  ;; Gate engine selection on a usable embedder. App-db mode gives every Postgres instance a pgvector
  ;; store, so without this the engine auto-activates with no embedder configured and every index and
  ;; query embed fails. available?/capable? skip the gate on purpose: an existing index still needs
  ;; maintenance while the embedder is temporarily unconfigured.
  (and (semantic.util/semantic-search-available?)
       (semantic.embedding/embedding-supported? (semantic.embedding/get-configured-model))))

(defonce ^:private hnsw-index-build-running? (atom false))

(defn build-hnsw-index-async!
  "Build the HNSW index on the active semantic search index in the background, returning promptly.

  No-ops when semantic search isn't active or this process already has a build running. Database-level
  coordination in [[semantic.pgvector-api/ensure-active-hnsw-index!]] serializes builds across instances."
  []
  (when (and (semantic.util/semantic-search-active?)
             (compare-and-set! hnsw-index-build-running? false true))
    (future
      (try
        (semantic.pgvector-api/ensure-active-hnsw-index! (semantic.env/get-pgvector-datasource!)
                                                         (semantic.env/get-index-metadata))
        (catch Throwable t
          (log/errorf "Failed to build HNSW index for semantic search: %s" (ex-message t)))
        (finally
          (reset! hnsw-index-build-running? false)))))
  nil)

(defn- with-zero-semantic-distance-score
  "Append a zero semantic distance score to fallback score breakdowns."
  [search-ctx results]
  ;; Neither keyword engine computes semantic distance. Keep AppDB scores lazy until pagination.
  (let [entry {:name         :semantic-distance
               :score        0
               :weight       (search.config/weight search-ctx :semantic-distance)
               :contribution 0}]
    (map (fn [result]
           (cond-> result
             (contains? result :all-scores) (update :all-scores concat [entry])))
         results)))

(defenterprise results
  "Enterprise implementation of semantic search results.
  A blank query can fall back to the keyword engine.
  A nonblank query with raw hits and fewer final results than
  [[semantic.settings/semantic-search-min-results-threshold]] appends results from the fallback engine,
  even if permission checks removed every raw hit.
  A query scoped to a Collection appends them even without raw hits, because the scope applies before the count.
  In the `:metabot` context, only blank queries can get supplemental results.
  If semantic search throws, any context can fall back to the keyword engine."
  :feature :semantic-search
  [search-ctx]
  (tracing/with-span :search "search.semantic.execute" {:search/query-length (count (:search-string search-ctx))}
    (try
      (let [{:keys [results raw-count]}
            (semantic.pgvector-api/query (semantic.env/get-pgvector-datasource!)
                                         (semantic.env/get-index-metadata)
                                         search-ctx)
            final-count (count results)
            threshold   (semantic.settings/semantic-search-min-results-threshold)
            ;; :search-string is nil when using search to populate the list of tables for a given database in the
            ;; native query editor. Semantic search doesn't support this, so fallback in this case.
            blank?      (str/blank? (:search-string search-ctx))
            ;; The SQL drops hits outside the Collection before `raw-count`, so zero hits there does not mean
            ;; that nothing matches the query, and the keyword engine can still have matches in the Collection.
            scoped?     (some? (get-in search-ctx [:filters :collection-id]))]
        (if (or (>= final-count threshold)
                (and (not blank?)
                     (or (and (zero? raw-count) (not scoped?))
                         ;; Metabot and MCP search run their keyword queries on the fallback engine themselves, and an
                         ;; agent can search again, so a short list stays short rather than mixing in another
                         ;; engine's matches.
                         (= :metabot (:context search-ctx)))))
          ;; The SQL limit applies before the permission check, the collection filter and the choice of vector hits,
          ;; so search cannot count the rows it cut. Under the default brute-force strategy the limit applies after
          ;; the SQL filters and any distance cutoff, so the query fills it whenever more candidates match, and an
          ;; exact fit also reads as cut. The HNSW strategies pick their candidates before the filters or stop
          ;; scanning early, so a result they cut can read as whole. The flag counts rows the user cannot read, so
          ;; it says only that the SQL query found a limit's worth of candidates; it reveals nothing about which.
          (mark-truncated results (>= raw-count (semantic.settings/semantic-search-results-limit)))
          ;; Supplement a short result list for an eligible search, including a blank query.
          (let [fallback (fallback-engine)]
            (log/debugf "Semantic search returned %d final results (< %d) from %d raw results, supplementing with %s search"
                        final-count threshold raw-count fallback)
            (analytics/inc! :metabase-search/semantic-fallback-triggered {:fallback-engine fallback})
            (analytics/observe! :metabase-search/semantic-results-before-fallback final-count)
            (when (some-> (:offset-int search-ctx) pos?)
              (log/warn "Using an offset with semantic search will produce strange results, e.g. missing expected results, or duplicating them across pages"))
            (let [total-limit      (semantic.settings/semantic-search-results-limit)
                  fallback-results (try
                                     (cond->> (fallback-results search-ctx fallback)
                                       ;; The in-place engine returns a reducible (but not seqable) result that needs to
                                       ;; be realized before we concat and dedup with the semantic engine results.
                                       ;; Only a test makes it the fallback, since it left the engine precedence; this
                                       ;; goes with the engine (BOT-2874).
                                       (= :search.engine/in-place fallback)
                                       (into [] (comp (map t2.realize/realize)
                                                      (take (inc total-limit)))))
                                     (catch Throwable t
                                       (log/warnf "Semantic search fallback errored, ignoring: %s" (ex-message t))
                                       []))
                  fallback-results (take (inc total-limit) fallback-results)
                  _                (analytics/observe! :metabase-search/semantic-fallback-results-usage
                                                       (min total-limit (count fallback-results)))
                  combined-results (concat results (with-zero-semantic-distance-score search-ctx fallback-results))
                  deduped-results  (m/distinct-by (juxt :model :id) combined-results)
                  ;; Like the row cap in search, this counts the rows the limit cut before search scores and
                  ;; checks them, so the result reads as cut when a dropped row could have matched.
                  [kept extra]     (split-at total-limit deduped-results)]
              (mark-truncated kept (or (>= raw-count total-limit) (seq extra)))))))
      (catch Exception e
        (log/errorf "Error executing semantic search, falling back to appdb: %s" (ex-message e))
        (let [fallback (fallback-engine)]
          (analytics/inc! :metabase-search/semantic-error-fallback {:fallback-engine fallback})
          (if fallback
            (fallback-results search-ctx fallback)
            (throw (ex-info "Error executing semantic search" {:type :semantic-search-error} e))))))))

(defenterprise update-index!
  "Enterprise implementation of semantic index updating."
  :feature :semantic-search
  [document-reducible]
  (let [pgvector       (semantic.env/get-pgvector-datasource!)
        index-metadata (semantic.env/get-index-metadata)]
    (if-not (index-active? pgvector index-metadata)
      (log/debug "update-index! called prior to init!")
      (semantic.pgvector-api/gate-updates!
       pgvector
       index-metadata
       document-reducible))))

(defenterprise delete-from-index!
  "Enterprise implementation of semantic index deletion."
  :feature :semantic-search
  [model ids]
  (let [pgvector       (semantic.env/get-pgvector-datasource!)
        index-metadata (semantic.env/get-index-metadata)]
    (if-not (index-active? pgvector index-metadata)
      (log/debug "delete-from-index! called prior to init!")
      (semantic.pgvector-api/gate-deletes!
       pgvector
       index-metadata
       model
       ids))))

(defenterprise diagnose
  "Enterprise implementation of the semantic search engine-owned diagnostic stages."
  :feature :semantic-search
  [search-ctx expected-model expected-id]
  (let [pgvector       (semantic.env/get-pgvector-datasource!)
        index-metadata (semantic.env/get-index-metadata)]
    (if-not (index-active? pgvector index-metadata)
      {:type :missing-from-index :details {:reason :no-active-index}}
      (let [diagnosis (semantic.pgvector-api/diagnose pgvector index-metadata search-ctx expected-model expected-id)]
        (cond-> diagnosis
          (and (= :not-matching (:type diagnosis))
               (not= :metabot (:context search-ctx))
               (pos? (semantic.settings/semantic-search-min-results-threshold)))
          (assoc :type :needs-fallback-check))))))

;; NOTE:
;; we're currently not returning stats from `init!` as the async nature means
;; we'd report skewed values for the `metabase-search` metrics.

(defenterprise init!
  "Initialize the semantic search table and populate it with initial data."
  :feature :semantic-search
  [searchable-documents opts]
  (let [pgvector        (semantic.env/get-pgvector-datasource!)
        index-metadata  (semantic.env/get-index-metadata)
        embedding-model (semantic.env/get-configured-embedding-model)]
    (semantic.pgvector-api/init-semantic-search! pgvector index-metadata embedding-model opts)
    (semantic.pgvector-api/gate-updates! pgvector index-metadata searchable-documents)
    nil))

(defenterprise repair-index!
  "Brings the semantic search index into consistency with the provided document set.
  Does not fully reinitialize the index, but will add missing documents and remove stale ones.
  Returns the repaired index ID, its stale-orphan count, and the pgvector timestamp captured before reading
  the canonical stream."
  :feature :semantic-search
  [searchable-documents]
  (let [pgvector       (semantic.env/get-pgvector-datasource!)
        index-metadata (semantic.env/get-index-metadata)
        snapshot-at    (capture-repair-snapshot-at pgvector)
        active-state   (semantic.index-metadata/get-active-index-state pgvector index-metadata)]
    (if-not active-state
      ;; Semantic can become active at runtime (license applied, or added to additional-search-engines)
      ;; without init! ever having run; initializing here lets the periodic repair task backfill the index.
      (do
        (log/info "No active semantic index, initializing it instead of repairing")
        (semantic.pgvector-api/init-semantic-search!
         pgvector index-metadata (semantic.env/get-configured-embedding-model) {})
        (semantic.repair/with-repair-table!
          pgvector
          index-metadata
          (fn [repair-table-name]
            (semantic.pgvector-api/gate-updates! pgvector index-metadata searchable-documents
                                                 :repair-table repair-table-name)
            {:index-id       (-> (semantic.index-metadata/get-active-index-state pgvector index-metadata)
                                 :metadata-row
                                 :id)
             :orphans        0
             :snapshot-at    snapshot-at})))
      (semantic.repair/with-repair-table!
        pgvector
        index-metadata
        (fn [repair-table-name]
          ;; Re-gate all provided documents, populating the repair table as we go
          (semantic.pgvector-api/gate-updates! pgvector index-metadata searchable-documents
                                               :repair-table repair-table-name)
          ;; Counted BEFORE this run's gate-deletes, so the lost deletes found below (in-flight cleanup the
          ;; indexer typically clears within minutes) don't read as a garbage spike that stands until the
          ;; next hourly repair; see [[semantic.repair/count-stale-orphans]] for the full contract.
          (let [orphans (semantic.repair/count-stale-orphans pgvector
                                                             (-> active-state :index :table-name)
                                                             (:gate-table-name index-metadata)
                                                             repair-table-name
                                                             (semantic.dlq/dlq-table-name-kw
                                                              index-metadata
                                                              (-> active-state :metadata-row :id))
                                                             (:metadata-row active-state))]
            ;; Gate deletes for documents absent from the current searchable set.
            (when-let [ids-by-model
                       (semantic.repair/find-lost-deletes-by-model
                        pgvector (:gate-table-name index-metadata) repair-table-name)]
              (doseq [[model ids] ids-by-model]
                (log/infof "Repairing lost deletes for model %s: deleting %d documents" model (count ids))
                (semantic.pgvector-api/gate-deletes! pgvector index-metadata model ids)))
            {:index-id       (-> active-state :metadata-row :id)
             :orphans        orphans
             :snapshot-at    snapshot-at}))))))

(comment
  (update-index! [{:model "card"
                   :id "1"
                   :searchable_text "This is a test card"}
                  {:model "card"
                   :id "2"
                   :searchable_text "This is a test card too"}
                  {:model "dashboard"
                   :id "3"
                   :searchable_text "This is a test dashboard"}])
  (delete-from-index! "card" ["1" "2"])

  ;; repair-index! testing
  (require '[metabase.search.ingestion :as search.ingestion])
  (def all-docs (search.ingestion/searchable-documents))
  (repair-index! all-docs))
