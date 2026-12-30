(ns metabase.analytics.prometheus.metrics
  "Declarations of the Prometheus metrics Metabase exports.
  The namespace [[metabase.analytics.prometheus]] registers them and serves the registry.

  Every label value, and every histogram bucket, is one more time series on each instance, so changes here get a
  cardinality review."
  (:require
   [iapetos.collector :as collector]
   [iapetos.core :as prometheus])
  (:import
   (io.prometheus.client.hotspot
    GarbageCollectorExports
    MemoryPoolsExports
    StandardExports
    ThreadExports)))

(set! *warn-on-reflection* true)

(defn- jvm-collectors
  "JVM collectors. Essentially duplicating [[iapetos.collector.jvm]] namespace so we can set our own namespaces rather
  than \"iapetos_internal\""
  []
  [(collector/named {:namespace "metabase_application"
                     :name      "jvm_gc"}
                    (GarbageCollectorExports.))
   (collector/named {:namespace "metabase_application"
                     :name      "jvm_standard"}
                    (StandardExports.))
   (collector/named {:namespace "metabase_application"
                     :name      "jvm_memory_pools"}
                    (MemoryPoolsExports.))
   (collector/named {:namespace "metabase_application"
                     :name      "jvm_threads"}
                    (ThreadExports.))
   (prometheus/histogram :metabase_application/jvm_hiccups
                         {:description "Duration in milliseconds of system-induced pauses."})
   (prometheus/gauge :metabase_application/jvm_allocation_rate
                     {:description "Heap allocation rate in bytes/sec."})])

(defn- jetty-collectors
  []
  [(prometheus/counter :jetty/requests-total
                       {:description "Number of requests"})
   (prometheus/gauge :jetty/requests-active
                     {:description "Number of requests currently active"})
   (prometheus/gauge :jetty/requests-max
                     {:description "Maximum number of requests that have been active at once"})
   (prometheus/gauge :jetty/request-time-max-seconds
                     {:description "Maximum time spent executing a request"})
   (prometheus/counter :jetty/request-time-seconds-total
                       {:description "Total time spent executing requests"})
   (prometheus/counter :jetty/dispatched-total
                       {:description "Number of requests handled"})
   (prometheus/gauge :jetty/dispatched-active
                     {:description "Number of active requests being handled"})
   (prometheus/gauge :jetty/dispatched-active-max
                     {:description "Maximum number of active requests handled"})
   (prometheus/gauge :jetty/dispatched-time-max
                     {:description "Maximum time spent dispatching a request"})
   (prometheus/counter :jetty/dispatched-time-seconds-total
                       {:description "Total time spent handling requests"})
   (prometheus/counter :jetty/async-requests-total
                       {:description "Total number of async requests"})
   (prometheus/gauge :jetty/async-requests-waiting
                     {:description "Currently waiting async requests"})
   (prometheus/gauge :jetty/async-requests-waiting-max
                     {:description "Maximum number of waiting async requests"})
   (prometheus/counter :jetty/async-dispatches-total
                       {:description "Number of requests that have been asynchronously dispatched"})
   (prometheus/counter :jetty/expires-total
                       {:description "Number of async requests that have expired"})
   (prometheus/counter :jetty/responses-total
                       {:description "Total response grouped by status code"
                        :labels [:code]})
   (prometheus/counter :jetty/responses-bytes-total
                       {:description "Total number of bytes across all responses"})])

(defn- product-collectors
  []
  ;; Iapetos will use "default" if we do not provide a namespace, so explicitly set, e.g. `metabase-email`:
  [(prometheus/gauge :metabase-info/build
                     {:description "An info metric used to attach build info like version, which is high cardinality."
                      :labels [:tag :hash :date :version :major-version]})
   (prometheus/gauge :metabase-startup/jvm-to-complete-millis
                     {:description "Duration in milliseconds from JVM start to Metabase initialization complete."})
   (prometheus/gauge :metabase-startup/init-duration-millis
                     {:description "Duration in milliseconds of the init!* function execution."})
   (prometheus/counter :metabase-csv-upload/failed
                       {:description "Number of failures when uploading CSV."})
   (prometheus/counter :metabase-bug-report/legacy-reporter
                       {:description "Number of Slack bug reports whose reporter was sent as a name/email object instead of a boolean."})
   (prometheus/counter :metabase-email/messages
                       {:description "Number of emails sent."})
   (prometheus/counter :metabase-email/message-errors
                       {:description "Number of errors when sending emails."})
   (prometheus/counter :metabase-geocoding/requests
                       {:description "Number of successful IP geocoding requests via GeoJS."})
   (prometheus/counter :metabase-geocoding/errors
                       {:description "Number of errors when geocoding IP addresses via GeoJS."})
   (prometheus/counter :metabase-scim/response-ok
                       {:description "Number of successful responses from SCIM endpoints"})
   (prometheus/counter :metabase-scim/response-error
                       {:description "Number of error responses from SCIM endpoints"})
   (prometheus/counter :metabase-query-processor/metrics-adjust
                       {:description "Number of queries with metrics processed by the metrics adjust middleware."})
   (prometheus/counter :metabase-query-processor/metrics-adjust-errors
                       {:description "Number of errors when processing metrics in the metrics adjust middleware."})
   (prometheus/gauge   :metabase-query-processor/computed-weak-map-queries
                       {:description "Number of queries cached in lib.computed/weak-map."})
   (prometheus/gauge   :metabase-card/unique-cards-failed-conversion
                       {:description "Number of distinct cards which have :dataset_query {}, meaning MBQL 4 to 5 conversion failed."})
   (prometheus/gauge :metabase-database/status
                     {:description "Does a given database using driver pass a health check."
                      :labels [:driver :healthy :reason :connection-type]})
   (prometheus/counter :metabase-query-processor/query
                       {:description "Did a query run by a specific driver succeed or fail"
                        :labels [:driver :status :is-stats]})
   (prometheus/counter :metabase-query-processor/cache-lookups
                       {:description "Results-cache lookups of cacheable queries, by outcome (fresh, stale, miss, ignored, canceled)."
                        :labels [:outcome]})
   (prometheus/counter :metabase-query-processor/cache-writes
                       {:description "Results-cache writes after a query ran, by outcome (stored, ineligible, not-stored)."
                        :labels [:outcome]})
   (prometheus/counter :metabase-query-processor/cache-bytes-written
                       {:description "Serialized bytes of query results written to the results cache."})
   (prometheus/histogram :metabase-app-db/cluster-lock-body-ms
                         {:description (str "Duration in milliseconds that the body of a cluster lock ran. "
                                            "The lock can be held for longer, until an enclosing transaction ends. "
                                            "Each attempt of a retried body counts, and so does each nested lock.")
                          :buckets     [100       ; above this, a quick body is creeping towards the target
                                        1000      ; the target, and how long one attempt to take a lock waits by default
                                        10000     ; the limit: a waiter with the default retries has given up
                                        60000     ; one attempt to take a workspace lock has timed out
                                        300000    ; about when a waiter for a workspace lock gives up
                                        ;; by default, about when the connection pool closes a detached lock's connection
                                        3600000]})
   (prometheus/histogram :metabase-remote-sync/export-duration-ms
                         {:description "Duration in milliseconds that remote-sync exports took."
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-remote-sync/exports
                       {:description "Number of remote-sync export calls"})
   (prometheus/counter :metabase-remote-sync/exports-failed
                       {:description "Number of failed remote-sync export calls"})
   (prometheus/histogram :metabase-remote-sync/import-duration-ms
                         {:description "Duration in milliseconds that remote-sync imports took."
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-remote-sync/imports
                       {:description "Number of remote-sync import calls"})
   (prometheus/counter :metabase-remote-sync/imports-failed
                       {:description "Number of failed remote-sync import calls"})
   (prometheus/counter :metabase-remote-sync/git-operations
                       {:description "Number of git operations"
                        :labels [:operation :remote]})
   (prometheus/counter :metabase-remote-sync/git-operations-failed
                       {:description "Number of failed git operations"
                        :labels [:operation :remote]})
   ;; Shared: semantic search and entity retrieval each provision their own tables in it, as more may later.
   ;; At most one is available at a time: a dedicated MB_PGVECTOR_DB_URL always wins over the app db.
   (prometheus/gauge :metabase-pgvector/store-available
                     {:description "Whether the given pgvector storage is available to this instance."
                      :labels      [:storage]})
   ;; Probed hourly, so an outage takes up to that long to show up. The dedicated probe opens its own
   ;; connection, so a store that is up but whose pool is saturated still reads as connected --
   ;; c3p0_* covers that. The app-db probe shares the application pool, and does not.
   (prometheus/gauge :metabase-pgvector/store-connected
                     {:description "Whether the last connection probe to the given pgvector storage succeeded."
                      :labels      [:storage]})
   ;; Absent until a probe succeeds, and reset when the instance changes which backing it uses.
   (prometheus/gauge :metabase-pgvector/store-last-success-timestamp-seconds
                     {:description "Unix timestamp of the last successful probe to the given pgvector storage."
                      :labels      [:storage]})
   (prometheus/counter :metabase-search/index-reindexes
                       {:description "Number of reindexed search entries"
                        :labels      [:model]})
   (prometheus/counter :metabase-search/index-updates
                       {:description "Number of updated search entries"
                        :labels      [:model]})
   (prometheus/counter :metabase-search/index-error
                       {:description "Number of errors encountered when indexing for search"})
   (prometheus/counter :metabase-search/appdb-index-batches-skipped
                       {:description "Number of search index batches skipped because the upsert errored."
                        :labels      [:table-type]})
   (prometheus/counter :metabase-search/index-documents-skipped
                       {:description "Number of individual search documents skipped because building the document errored."
                        :labels      [:model]})
   (prometheus/counter :metabase-search/index-update-ms
                       {:description "Total number of ms updating the index"})
   (prometheus/histogram :metabase-search/index-update-duration-ms
                         {:description "Duration in milliseconds that index update jobs took."
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-search/index-reindex-ms
                       {:description "Total number of ms reindexing the index"})
   (prometheus/histogram :metabase-search/index-reindex-duration-ms
                         {:description "Duration in milliseconds that index reindex jobs took."
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-search/reindex-lease-events
                       {:description "Search reindex lease outcomes and failures by engine."
                        :labels      [:engine :event]})
   (prometheus/histogram :metabase-search/reindex-lease-held-duration-ms
                         {:description "Duration in milliseconds that a search reindex lease was held."
                          :labels      [:engine]
                          ;; Few edges, to keep the series count down. A process that finds the lease busy gives up
                          ;; after 5 s. `index-reindex-duration-ms` covers successful rebuilds up to 10 min in more
                          ;; detail. Rebuilds are scheduled hourly, so a hold of over 1 h can make the next one get
                          ;; skipped, and one of over 30 min warns of that.
                          :buckets     [5000 600000 1800000 3600000]})
   (prometheus/gauge :metabase-search/appdb-index-size
                     {:description "Estimated number of rows in this instance's active appdb search index table."})
   (prometheus/gauge :metabase-search/semantic-index-size
                     {:description "Number of rows in the active semantic index table."})
   (prometheus/gauge :metabase-search/semantic-dlq-size
                     {:description "Number of rows in the active semantic index dead-letter-queue table."})
   (prometheus/gauge :metabase-search/semantic-gate-size
                     {:description "Number of rows in the semantic gate table"})
   (prometheus/gauge :metabase-search/queue-size
                     {:description "Number of updates on the search indexing queue."})
   (prometheus/histogram :metabase-search/operation-duration-ms
                         {:description (str "Search duration in milliseconds, once per API search, Metabot search or "
                                            "ranked MCP search that reaches its handler, searches with no query text "
                                            "included; for MCP the timer covers the search and its collection paths, "
                                            "not the response built from them. Agent API searches are not counted. The "
                                            "caller is `api`, `metabot` or `mcp`. `metabase-search/operations` counts "
                                            "the same searches by outcome.")
                          :labels      [:caller]
                          ;; Few edges, to keep the series count down. 30000 is the search-permit timeout and the
                          ;; default app-DB pool checkout timeout, so the share of searches that took longer than 30 s
                          ;; reads straight from a bucket.
                          :buckets     [10 50 100 250 1000 2500 10000 30000]})
   (prometheus/counter :metabase-search/operations
                       {:description (str "Searches counted by `metabase-search/operation-duration-ms`, by caller and "
                                          "outcome. The outcome is `success`, `partial` (a Metabot search completed "
                                          "although some of its queries failed, for example by timing out waiting "
                                          "for a shared search permit, even if it found nothing), `rejected` (the "
                                          "handler threw a 4xx error) or `error`. A Metabot search where no query "
                                          "succeeds, and an MCP search where any query fails, take the outcome of the "
                                          "first failure, and a permit timeout is `error`.")
                        :labels      [:caller :outcome]})
   (prometheus/histogram :metabase-search/rank-duration-ms
                         {:description (str "Duration in milliseconds of successful rank stages, by engine (`appdb`, "
                                            "`in-place` or `semantic`), for nonblank API, Metabot and MCP queries. "
                                            "Includes engine execution and permission filtering, and on the semantic "
                                            "engine any keyword fallback. One Metabot or MCP search can execute "
                                            "several ranks in parallel.")
                          :labels      [:engine]
                          :buckets     [10 50 100 250 1000 2500 10000 30000]})
   (prometheus/counter :metabase-search/stage-ms
                       {:description (str "Total milliseconds spent in each search stage, by caller, failures and "
                                          "searches with no query text included. Every caller records `rank` and "
                                          "`page`; API searches add `model-set` when they count available models, and "
                                          "Metabot and MCP searches add `queue` (waiting for a shared search permit) "
                                          "and `enrich`. Stages do not nest, but Metabot and MCP searches queue and "
                                          "rank their queries on parallel workers, so their `queue` and `rank` totals "
                                          "are worker time and can exceed wall-clock time. Agent API searches are not "
                                          "counted.")
                        :labels      [:caller :stage]})
   (prometheus/counter :metabase-search/permit-attempts
                       {:description (str "Attempts to take one of the search permits shared by Metabot, MCP and Agent "
                                          "API searches, by outcome: `acquired`, `timeout`, `interrupted` or `error`. "
                                          "API searches take no permit.")
                        :labels      [:outcome]})
   ;; Refreshed at scrape time by the `pull-collector` in `metabase.metabot.tools.search`. They sample the permits, so
   ;; they miss a burst between two scrapes. The attempts counter sees every attempt, and the `queue` stage of
   ;; `stage-ms` sums the waits of Metabot and MCP searches.
   (prometheus/gauge :metabase-search/permits-in-use
                     {:description "Shared search permits held now. One Metabot or MCP search can hold all of them."})
   (prometheus/gauge :metabase-search/permits-waiting
                     {:description (str "Search workers waiting now for a shared search permit, an estimate. One "
                                        "Metabot or MCP search runs up to one worker per permit.")})
   (prometheus/counter :metabase-search/response-ok
                       {:description "Number of successful search requests."})
   (prometheus/counter :metabase-search/response-error
                       {:description "Number of errors when responding to search requests."})
   (prometheus/histogram :metabase-search/response-results
                         {:description (str "Distribution of the total number of results matched by an API search "
                                            "request, before pagination and capped at 1000.")
                          ;; `:total` is capped at *db-max-results* (1000).
                          :buckets [0 1 2 5 10 25 50 100 250 500 1000]})
   (prometheus/gauge :metabase-search/engine-configuration-mismatch
                     {:description "Whether the configured search engine is unknown or unsupported."})
   (prometheus/gauge :metabase-search/engine-default
                     {:description "Whether a given engine is being used as the default. User can override via cookie."
                      :labels [:engine]})
   (prometheus/gauge :metabase-search/engine-active
                     {:description "Whether a given engine is active. This does NOT mean that it is the default."
                      :labels [:engine]})
   (prometheus/counter :metabase-search/semantic-embedding-tokens
                       {:description (str "Number of tokens consumed by the given embedding model and provider. "
                                          "Not all providers track token use.")
                        :labels [:model :provider]})
   (prometheus/counter :metabase-search/semantic-token-tracking-failures
                       {:description (str "Number of embedding calls whose token-tracking row failed to save, "
                                          "so semantic_search_token_tracking undercounts their tokens.")
                        :labels [:model]})
   (prometheus/counter :metabase-search/semantic-permission-filter-ms
                       {:description "Total number of ms spent filtering readable docs"})
   (prometheus/counter :metabase-search/semantic-collection-filter-ms
                       {:description "Total number of ms spent filtering search results by collection"})
   (prometheus/counter :metabase-search/semantic-collection-id-filter-ms
                       {:description "Total number of ms spent filtering search results by collection id"})
   (prometheus/counter :metabase-search/semantic-search-ms
                       {:description "Total number of ms spent performing a semantic search"
                        :labels [:embedding-model]})
   (prometheus/counter :metabase-search/semantic-embedding-ms
                       {:description "Total number of ms spent calculating the embedding of the search string"
                        :labels [:embedding-model]})
   (prometheus/counter :metabase-search/semantic-db-query-ms
                       {:description "Total number of ms spent querying the search index"
                        :labels [:embedding-model]})
   ;; the four semantic-vector-* diagnostics are emitted only while the semantic-search-explain setting is on
   (prometheus/counter :metabase-search/semantic-vector-inner-ms
                       {:description "Total ms spent in the inner vector subquery (diagnostic, off by default)"
                        :labels [:strategy]})
   (prometheus/counter :metabase-search/semantic-vector-tuples-scanned
                       {:description "Total tuples the vector scan visited, returned plus filter-removed (diagnostic, off by default)"
                        :labels [:strategy]})
   (prometheus/counter :metabase-search/semantic-prefilter-pool-size
                       {:description "Total rows a filter-first (brute-force) scan would have computed distances over (diagnostic, off by default)"
                        :labels [:strategy]})
   (prometheus/counter :metabase-search/semantic-vector-scan-used-index
                       {:description "Count of vector searches by strategy and the plan node chosen for the index-table scan (diagnostic, off by default)"
                        :labels [:strategy :plan-node]})
   (prometheus/counter :metabase-search/semantic-appdb-scores-ms
                       {:description "Total number of ms spent adding appdb-based scores"})
   (prometheus/counter :metabase-search/semantic-fallback-triggered
                       {:description "Number of times semantic search triggered fallback to appdb search due to insufficient results"
                        :labels [:fallback-engine]})
   (prometheus/counter :metabase-search/semantic-error-fallback
                       {:description "Number of times semantic search failed with an error and fell back to another engine"
                        :labels [:fallback-engine]})
   (prometheus/histogram :metabase-search/semantic-results-before-fallback
                         {:description "Distribution of result counts from semantic search when fallback is triggered"
                          :buckets [0 1 5 10 20 50 100]})
   (prometheus/histogram :metabase-search/semantic-fallback-results-usage
                         {:description "Distribution of count of fallback results used to supplement semantic search"
                          :buckets [0 1 5 10 20 50 100]})
   (prometheus/histogram :metabase-search/semantic-gate-write-ms
                         {:description "Distribution of semantic search gate write latency"
                          :buckets [1 10 50 100 500 1000 2000 5000 10000 20000]})
   (prometheus/histogram :metabase-search/semantic-gate-timeout-ms
                         {:description "Distribution of caught semantic search gate timeout durations"
                          :buckets     [4000 5000 6000 7000 8000 9000 10000 15000 30000 60000]})
   (prometheus/counter :metabase-search/semantic-gate-write-documents
                       {:description "Total number of gate documents issued to the semantic search gate table"})
   (prometheus/counter :metabase-search/semantic-gate-write-modified
                       {:description "Total number of records modified in the gate table"})
   (prometheus/counter :metabase-search/semantic-indexer-loop-ms
                       {:description "Total number of ms spent in the semantic search indexer loop"})
   (prometheus/counter :metabase-search/semantic-indexer-sleep-ms
                       {:description "Total number of ms the semantic indexer loop had control but was asleep"})
   (prometheus/histogram :metabase-search/semantic-indexer-poll-to-poll-interval-ms
                         {:description "Distribution of time elapsed between semantic search indexer polls (pg clock)"
                          :buckets [10 100 1000 5000 10000 20000 60000 300000 600000]})
   (prometheus/counter :metabase-search/semantic-indexer-read-gate-poll-ms
                       {:description "Total number of ms the semantic search indexer spent polling the gate"})
   (prometheus/counter :metabase-search/semantic-indexer-read-documents-ms
                       {:description "Total number of ms the semantic search indexer spent looking up candidate document details"})
   (prometheus/counter :metabase-search/semantic-indexer-write-indexing-ms
                       {:description "Total number of ms the semantic search indexer spent actually indexing (includes embedding/hnsw indexing), NOTE 'normal' mode only"})
   (prometheus/counter :metabase-search/semantic-indexer-write-metadata-ms
                       {:description "Total number of ms the semantic indexer spent updating metadata (includes watermark/stall updates)"})
   (prometheus/gauge   :metabase-search/semantic-indexer-stalled
                       {:description "Whether or not the semantic search indexer is stalled - 0 = normal, 1 = stall"})
   (prometheus/counter :metabase-search/semantic-indexer-dlq-loop-ms
                       {:description "Total number of ms the semantic indexer spent in dead letter queue processing"})
   (prometheus/counter :metabase-search/semantic-indexer-dlq-successes
                       {:description "Number of successful semantic search DLQ retries"})
   (prometheus/counter :metabase-search/semantic-indexer-dlq-failures
                       {:description "Number of failed semantic search DLQ retries"})
   ;; library entity index (entity-retrieval) reconciliation
   (prometheus/histogram :metabase-entity-retrieval/reconcile-duration-ms
                         {:description "Duration (ms) of a library entity index reconcile run, labelled :scope full | targeted."
                          :labels      [:scope]
                          ;; One shared bucket set has to resolve both scopes, which differ by orders of
                          ;; magnitude: a `targeted` slice reconcile is typically sub-second, a `full` run
                          ;; seconds-to-minutes. Fine low-end buckets keep targeted from collapsing into one
                          ;; bucket; the high end still covers a full run. (~1ms -> 10min)
                          :buckets     [1 10 50 100 250 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-entity-retrieval/docs-inserted
                       {:description "Number of documents embedded and inserted into the library entity index."})
   (prometheus/counter :metabase-entity-retrieval/docs-deleted
                       {:description "Number of documents garbage-collected from the library entity index."})
   (prometheus/counter :metabase-entity-retrieval/search-failed
                       {:description "Number of library entity index searches that errored and returned no results (e.g. a dimension mismatch before the next reconcile heals it). The nlq profile has no in-profile fallback once the curated tool is offered, so this is a real failure."})
   (prometheus/gauge :metabase-entity-retrieval/index-documents
                     {:description "Number of documents in the library entity index, as of the last full reconcile."})
   (prometheus/gauge :metabase-entity-retrieval/index-entities
                     {:description "Number of distinct entities in the library entity index, as of the last full reconcile."})
   ;; Search-index health, one series per logical index. Implementations publish these through
   ;; metabase.search.index-health; labels identify stable logical indexes, never physical table names.
   (prometheus/gauge :metabase-search/index-coverage-ratio
                     {:description (str "Fraction (0-1) of the items that should be indexed that actually are, "
                                        "per search index.")
                      :labels      [:index]})
   (prometheus/gauge :metabase-search/index-garbage-count
                     {:description (str "Absolute number of indexed items that should not be indexed "
                                        "(orphaned or no longer a candidate), per search index.")
                      :labels      [:index]})
   (prometheus/gauge :metabase-search/index-staleness-seconds
                     {:description (str "Age in seconds of the oldest known-pending change not yet reflected "
                                        "in the index (indexer/reconcile backlog), per search index.")
                      :labels      [:index]})
   ;; data-complexity-score timing
   ;; 1ms → 1min buckets; widen later if real-world runs push past a minute.
   (prometheus/histogram :metabase-data-complexity/scoring-duration-ms
                         {:description "Duration (ms) of a full Data Complexity Score run end-to-end (enumerate + score for all three catalogs + Snowplow publish)."
                          :buckets     [1 10 50 100 500 1000 5000 10000 30000 60000]})
   (prometheus/histogram :metabase-data-complexity/phase-duration-ms
                         {:description "Duration (ms) of one stage (`enumerate` = DB fetch, `score` = in-memory scoring, `publish` = Snowplow emit) for one catalog within a Data Complexity Score run."
                          :labels      [:stage :catalog]
                          :buckets     [1 10 50 100 500 1000 5000 10000 30000 60000]})
   ;; content diagnostics scan (enterprise/content-diagnostics): one run/day/instance where the feature is on.
   ;; Counters throughout, no histogram: at one scan a day an instance contributes a single sample, so its
   ;; own bucket distribution is degenerate. The distribution worth having is the one across instances, and
   ;; Prometheus already keeps a series per instance - increase(scan_duration_ms_total[7d]) divided by
   ;; increase(scan_runs_total[7d]) is that instance's mean scan, which topk() ranks (naming the slow
   ;; instances, which buckets cannot) and quantile() aggregates into a fleet percentile.
   (prometheus/counter :metabase-content-diagnostics/scan-duration-ms
                       {:description "Total milliseconds spent running Content Diagnostics scans, by outcome; over scan-runs it gives the mean scan."
                        :labels      [:status]})
   (prometheus/counter :metabase-content-diagnostics/scan-runs
                       {:description "Number of Content Diagnostics scans, by outcome and, on failure, the stage that was running (none = succeeded, unknown = threw outside any stage)."
                        :labels      [:status :stage]})
   (prometheus/counter :metabase-content-diagnostics/scan-stage-ms
                       {:description "Total milliseconds Content Diagnostics scans spent in each stage (checker.<name>, enrich, insert, invalidate); bumped on stage success only."
                        :labels      [:stage]})
   (prometheus/counter :metabase-content-diagnostics/findings-persisted
                       {:description "Number of findings persisted by a Content Diagnostics scan that completed its insert stage, by finding type."
                        :labels      [:finding-type]})
   ;; explorations
   (prometheus/gauge :metabase-explorations/pending-queue-depth
                     {:description "Number of exploration_query rows currently in 'pending' status (awaiting execution by the explorations background runner)."})
   (prometheus/gauge :metabase-explorations/oldest-pending-age-seconds
                     {:description "Age in seconds of the oldest still-pending exploration_query (0 when the queue is empty)."})
   (prometheus/counter :metabase-explorations/queries-processed
                       {:description "Exploration queries processed."
                        :labels [:status]})
   ;; notification metrics
   (prometheus/counter :metabase-notification/send-ok
                       {:description "Number of successful notification sends."
                        :labels [:payload-type]})
   (prometheus/counter :metabase-notification/send-error
                       {:description "Number of errors when sending notifications."
                        :labels [:payload-type]})
   (prometheus/counter :metabase-notification/temp-storage
                       {:description "Number and type of temporary storage uses"
                        ;; memory, disk, above-threshold, truncated, not-limited
                        :labels [:storage]})
   (prometheus/histogram :metabase-notification/wait-duration-ms
                         {:description "Duration in milliseconds that notifications wait in the processing queue before being picked up for delivery."
                          :labels [:payload-type]
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/histogram :metabase-notification/send-duration-ms
                         {:description "Duration in milliseconds spent actively sending/delivering the notification after being picked up from the queue."
                          :labels [:payload-type]
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/histogram :metabase-notification/total-duration-ms
                         {:description "Total duration in milliseconds from when notification was queued until delivery completion (sum of wait and send durations)."
                          :labels [:payload-type]
                          ;; 1ms -> 10minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-notification/channel-send-ok
                       {:description "Number of successful channel sends."
                        :labels [:payload-type :channel-type]})
   (prometheus/counter :metabase-notification/channel-send-error
                       {:description "Number of errors when sending channel notifications."
                        :labels [:payload-type :channel-type]})
   (prometheus/gauge :metabase-notification/concurrent-tasks
                     {:description "Number of concurrent notification sends."})
   (prometheus/counter :metabase-notification/template-render
                       {:description "Number of notification template render attempts."
                        :labels [:template-type :channel-type]})
   (prometheus/counter :metabase-notification/template-create
                       {:description "Number of notification templates created."
                        :labels [:channel-type]})
   (prometheus/counter :metabase-notification/template-update
                       {:description "Number of notification templates updated."
                        :labels [:channel-type]})
   (prometheus/counter :metabase-notification/image-buffer-pooled
                       {:description "Number of chart rasterization images backed by a pooled buffer."})
   (prometheus/counter :metabase-notification/image-buffer-unpooled
                       {:description "Number of chart rasterization images too large for the pool, allocated fresh."})
   (prometheus/counter :metabase-gsheets/connection-creation-began
                       {:description "How many times the instance has initiated a Google Sheets connection creation."})
   (prometheus/counter :metabase-gsheets/connection-creation-error
                       {:description "How many failures there were when creating a Google Sheets connection."
                        :labels [:reason]})
   (prometheus/counter :metabase-sdk/response
                       {:description "Number of SDK embedding responses by status code."
                        :labels [:status]})
   (prometheus/counter :metabase-embedding-iframe/response
                       {:description "Number of iframe embedding responses by status code."
                        :labels [:status]})
   (prometheus/counter :metabase-embedding-iframe-full-app/response
                       {:description "Number of full-app iframe embedding responses by status code."
                        :labels [:status]})
   (prometheus/counter :metabase-embedding-iframe-static/response
                       {:description "Number of static iframe embedding responses by status code."
                        :labels [:status]})
   (prometheus/counter :metabase-embedding-public/response
                       {:description "Number of public embedding responses by status code."
                        :labels [:status]})
   (prometheus/counter :metabase-embedding-simple/response
                       {:description "Number of simple (modular) embedding responses by status code."
                        :labels [:status]})
   (prometheus/counter :metabase-gsheets/connection-deleted
                       {:description "How many times the instance has deleted their Google Sheets connection."})
   (prometheus/counter :metabase-gsheets/connection-manually-synced
                       {:description "How many times the instance has manually sync'ed their Google Sheets connection."})
   ;; transform metrics
   (prometheus/counter :metabase-transforms/job-runs-total
                       {:description "Total number of transform job runs started."
                        :labels [:run-method]})
   (prometheus/counter :metabase-transforms/job-runs-completed
                       {:description "Number of transform job runs that completed successfully."
                        :labels [:run-method]})
   (prometheus/counter :metabase-transforms/job-runs-failed
                       {:description "Number of transform job runs that failed."
                        :labels [:run-method]})
   (prometheus/histogram :metabase-transforms/job-run-duration-ms
                         {:description "Duration in milliseconds of transform job runs."
                          :labels [:run-method]
                          ;; 100ms -> 6 hours
                          :buckets [100 500 1000 5000 10000 30000 60000 300000 1800000 7200000 14400000 21600000]})
   (prometheus/counter :metabase-transforms/stage-started
                       {:description "Number of transform stages started."
                        :labels [:stage-type :stage-label]})
   (prometheus/counter :metabase-transforms/stage-completed
                       {:description "Number of transform stages completed successfully."
                        :labels [:stage-type :stage-label]})
   (prometheus/counter :metabase-transforms/stage-failed
                       {:description "Number of transform stages that failed."
                        :labels [:stage-type :stage-label]})
   (prometheus/histogram :metabase-transforms/stage-duration-ms
                         {:description "Duration in milliseconds of individual transform stages."
                          :labels [:stage-type :stage-label]
                          ;; 10ms -> 10 minutes
                          :buckets [10 100 500 1000 5000 10000 30000 60000 300000 600000]})
   (prometheus/histogram :metabase-transforms/data-transfer-bytes
                         {:description "Size in bytes of data transferred during transform stages."
                          :labels [:stage-label]
                          ;; 1KB -> 10GB
                          :buckets [1000 10000 100000 1000000 10000000 100000000 1000000000 10000000000]})
   (prometheus/histogram :metabase-transforms/data-transfer-rows
                         {:description "Number of rows transferred during transform stages."
                          :labels [:stage-label]
                          ;; 10 -> 10M rows
                          :buckets [10 100 1000 10000 100000 1000000 10000000]})
   (prometheus/counter :metabase-transforms/cancelation-requests
                       {:description "Number of transform run cancelation requests issued, labeled by status (ok, error)."
                        :labels [:status]})
   (prometheus/counter :metabase-transforms/cancelation-completed
                       {:description "Number of transform run cancelations that completed, labeled by outcome (success, timeout, error)."
                        :labels [:outcome]})
   (prometheus/histogram :metabase-transforms/cancelation-latency-ms
                         {:description "Duration in milliseconds from a cancelation request to its completion, labeled by outcome."
                          :labels [:outcome]
                          ;; 20s poll loop + 10min timeout sweep; buckets bracket both tails.
                          :buckets [100 500 1000 5000 10000 20000 30000 60000 120000 300000 600000]})
   (prometheus/histogram :metabase-transforms/incremental-rows
                         {:description "Source-available vs. target-processed row counts for incremental transform runs."
                          :labels [:type :full-incremental-run]
                          ;; Decade layout matches `data-transfer-rows`; `0` distinguishes empty
                          ;; windows from "small but nonzero work"; `100M` covers full-incremental
                          ;; rebuilds on large sources.
                          :buckets [0 10 100 1000 10000 100000 1000000 10000000 100000000]})
   ;; Python-transform specific metrics
   (prometheus/histogram :metabase-transforms/python-api-call-duration-ms
                         {:description "Duration of Python runner API calls."
                          :labels []
                          ;; 100ms -> 6 hours
                          :buckets [100 500 1000 5000 10000 30000 60000 300000 1800000 7200000 14400000 21600000]})
   (prometheus/counter :metabase-transforms/python-api-calls-total
                       {:description "Total number of Python runner API calls."
                        :labels [:status]})
   (prometheus/counter :metabase-transforms/timeouts-total
                       {:description "Number of transform runs and job runs marked timed out (per-run timeout handler or sweeper)."
                        :labels [:type]})
   (prometheus/histogram :metabase-transforms/timeout-detection-latency-ms
                         {:description "Time in ms between a transform run/job exceeding its timeout and the sweeper detecting it."
                          :labels [:type]
                          ;; Sweepers run every 10 minutes, so detection latency is bounded by sweep cadence.
                          ;; 0s -> 30 minutes covers normal case + tail when a sweep is delayed.
                          :buckets [0 1000 10000 30000 60000 120000 300000 600000 900000 1200000 1800000]})
   (prometheus/counter :metabase-transforms/inspector-discovery
                       {:description "Transform Inspector lens discovery calls."
                        :labels [:status]})
   (prometheus/counter :metabase-transforms/inspector-lens
                       {:description "Transform Inspector lens retrievals."
                        :labels [:lens-type :complexity :status]})
   (prometheus/histogram :metabase-transforms/inspector-query-duration-ms
                         {:description "Duration in ms of Transform Inspector lens query execution."
                          :labels [:lens-type :status]
                          ;; 1ms -> 10 minutes
                          :buckets [1 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/counter :metabase-token-check/attempt
                       {:description "Total number of token checks. Includes a status label."
                        :labels [:status]})
   ;; Connection-type telemetry (default / write-data / admin)
   (prometheus/counter :metabase-db-connection/write-op
                       {:description "JDBC connection pool acquisitions by connection type (default, write-data, or admin)."
                        :labels [:connection-type]})
   (prometheus/counter :metabase-db-connection/type-resolved
                       {:description "Non-default connection details resolved by effective-details (driver-agnostic). Only incremented when an overlay (write-data or admin details) is genuinely used, not on fallback."
                        :labels [:connection-type]})
   ;; SQL parsing metrics
   (prometheus/counter :metabase-sql-parsing/context-timeouts
                       {:description "Number of Python/GraalVM SQL parsing execution timeouts."})
   (prometheus/counter :metabase-sql-parsing/sqlglot-java-timeouts
                       {:description "Number of SQL parsing calls to the Java port of sqlglot that timed out."})
   (prometheus/counter :metabase-sql-parsing/context-acquisitions
                       {:description "Number of Python contexts acquired from the pool."})
   (prometheus/counter :metabase-sql-parsing/context-creations
                       {:description "Number of new Python contexts created."})
   (prometheus/counter :metabase-sql-parsing/context-disposals-expired
                       {:description "Number of Python contexts disposed, after idling or a timeout."})
   (prometheus/counter :metabase-sql-parsing/shadow-comparisons
                       {:description "Comparisons of the primary and shadow SQL parsers, by outcome."
                        :labels [:method :dialect :outcome]})
   (prometheus/histogram :metabase-sql-parsing/shadow-duration-ms
                         {:description "Duration in milliseconds of each parser's call in a shadow comparison."
                          :labels [:parser :method]
                          :buckets [1 5 10 25 50 100 250 500 1000 2500 5000 10000 30000]})
   (prometheus/gauge :metabase-sql-parsing/shadow-in-flight
                     {:description "Shadow SQL parser comparisons running or waiting to run, by shadow parser."
                      :labels [:parser]})
   ;; SQL tools operation metrics
   (prometheus/counter :metabase-sql-tools/operations-total
                       {:description "Total number of sql-tools operations started."
                        :labels [:parser :operation]})
   (prometheus/counter :metabase-sql-tools/operations-completed
                       {:description "Number of sql-tools operations completed successfully."
                        :labels [:parser :operation]})
   (prometheus/counter :metabase-sql-tools/operations-failed
                       {:description "Number of sql-tools operations that threw an exception."
                        :labels [:parser :operation]})
   (prometheus/histogram :metabase-sql-tools/operation-duration-ms
                         {:description "Duration in milliseconds of sql-tools operations."
                          :labels [:parser :operation]
                          :buckets [1 5 10 25 50 100 250 500 1000 2500 5000 10000 30000]})
   ;; Source swap metrics
   (prometheus/counter :metabase-source-swap/native-table-replacements
                       {:description "Number of table replacements in native SQL by a source swap, by driver."
                        :labels [:driver]})
   (prometheus/counter :metabase-source-swap/in-place-rename-failures
                       {:description (str "Table replacements in native SQL that could not rename the tables in place, "
                                          "by driver and reason.")
                        :labels [:driver :reason]})
   (prometheus/counter :metabase-source-swap/regenerating-rename-failures
                       {:description (str "Table replacements in native SQL that failed to rename the tables by "
                                          "regenerating the SQL, by driver.")
                        :labels [:driver]})
   ;; Pivot query processor metrics
   (prometheus/counter :metabase-query-processor-pivot/queries-finished
                       {:description "Pivot queries that reached a terminal state, by path and outcome."
                        :labels [:path :outcome]})
   (prometheus/histogram :metabase-query-processor-pivot/query-duration-ms
                         {:description "Duration in milliseconds of pivot queries, by path and outcome."
                          :labels [:path :outcome]
                          :buckets [500 2500 10000 60000 300000 600000]})
   (prometheus/gauge :metabase-query-processor-pivot/setting-enabled
                     {:description "Whether use-native-pivot-tables is enabled on this instance (0 or 1)."})
   ;; slackbot metrics
   (prometheus/counter :metabase-slackbot/responses-generated
                       {:description "Number of responses generated by the Slack bot."
                        :labels [:source :result]})
   (prometheus/histogram :metabase-slackbot/response-duration-ms
                         {:description "Duration in milliseconds of Slack bot response generation."
                          :labels [:source]
                          ;; 100ms -> 5 minutes
                          :buckets [100 500 1000 2500 5000 10000 30000 60000 120000 300000]})
   (prometheus/counter :metabase-slackbot/responses-deleted
                       {:description "Number of Slack bot responses deleted by users."})
   (prometheus/counter :metabase-slackbot/file-uploads
                       {:description "Number of files attached to Slack bot messages, by what became of each."
                        :labels [:result]})
   (prometheus/counter :metabase-slackbot/responses-truncated
                       {:description (str "Number of Slack bot responses truncated because they exceeded "
                                          "Slack's message limits.")})
   (prometheus/counter :metabase-slackbot/viz-links-dropped
                       {:description (str "Number of visualization query links dropped from Slack bot messages "
                                          "because the linked title exceeded Slack's block limits.")})
   (prometheus/counter :metabase-slackbot/responses-undeliverable
                       {:description (str "Number of Slack bot responses that reached the user as nothing at all, "
                                          "because the plain-text fallback failed too.")})
   ;; metabot / LLM agent metrics
   ;; The `:provider` label is one of the provider types in `metabase.llm.provider`, or `unknown` if a caller omits it.
   ;; Resolution rejects anything else, so the set only grows when a type joins the registry.
   ;; It is a projection of `:model`, which already carries the connection key, so it adds no series.
   (prometheus/counter :metabase-metabot/llm-requests
                       {:description "LLM provider API requests"
                        :labels [:model :source :provider]})
   (prometheus/counter :metabase-metabot/llm-retries
                       {:description "LLM provider retry attempts"
                        :labels [:model :source :provider]})
   (prometheus/counter :metabase-metabot/llm-errors
                       {:description "LLM provider API errors (excluding retries)"
                        :labels [:model :source :provider :error-type]})
   (prometheus/histogram :metabase-metabot/llm-duration-ms
                         {:description "LLM request duration (ms)"
                          :labels [:model :source :provider]
                          ;; 100 ms -> 2 minutes
                          :buckets [100 500 1000 2000 5000 10000 20000 30000 60000 120000]})
   (prometheus/counter :metabase-metabot/llm-input-tokens
                       {:description "LLM input tokens"
                        :labels [:model :source :provider]})
   (prometheus/counter :metabase-metabot/llm-output-tokens
                       {:description "LLM output tokens"
                        :labels [:model :source :provider]})
   (prometheus/counter :metabase-metabot/llm-cache-creation-tokens
                       {:description "LLM cache creation input tokens (Anthropic prompt caching)"
                        :labels [:model :source :provider]})
   (prometheus/counter :metabase-metabot/llm-cache-read-tokens
                       {:description "LLM cache read input tokens (Anthropic prompt caching)"
                        :labels [:model :source :provider]})
   (prometheus/histogram :metabase-metabot/llm-tokens-per-call
                         {:description "Tokens per LLM call"
                          :labels [:model :source :provider]
                          :buckets [1000 2500 5000 10000 20000 50000 100000 200000]})
   (prometheus/counter :metabase-metabot/agent-requests
                       {:description "Agent loop invocations"
                        :labels [:profile-id]})
   (prometheus/counter :metabase-metabot/agent-errors
                       {:description "Agent loop errors"
                        :labels [:profile-id]})
   (prometheus/histogram :metabase-metabot/agent-iterations
                         {:description "Iterations per agent run"
                          :labels [:profile-id]
                          :buckets [1 2 3 5 7 10 15 20 30 40]})
   (prometheus/histogram :metabase-metabot/agent-duration-ms
                         {:description "Full agent loop duration (ms)"
                          :labels [:profile-id]
                          ;; 100ms -> 10 minutes
                          :buckets [100 500 1000 5000 10000 30000 60000 120000 300000 600000]})
   (prometheus/histogram :metabase-metabot/message-persist-bytes
                         {:description "Size in bytes of persisted metabot message data (JSON)"
                          :labels [:profile-id]
                          ;; 1KB -> 5MB
                          :buckets [1000 5000 10000 50000 100000 500000 1000000 5000000]})
   (prometheus/counter :metabase-metabot/turn-started
                       {:description "A metabot turn was started (user row + assistant placeholder inserted)"
                        :labels [:profile-id]})
   (prometheus/counter :metabase-metabot/custom-expression-generate-requests
                       {:description "Custom expression generation requests"
                        :labels [:mode]})
   (prometheus/counter :metabase-metabot/custom-expression-generate-errors
                       {:description "Custom expression generation requests that returned an error"
                        :labels [:mode :reason]})
   (prometheus/counter :metabase-metabot/used-tables-extraction-total
                       {:description "Number of used-tables extractions attempted."})
   (prometheus/counter :metabase-metabot/used-tables-extraction-errors
                       {:description "Number of used-tables extractions that threw an unhandled exception."})
   (prometheus/counter :metabase-metabot/used-tables-extraction-warnings
                       {:description "Number of used-table extraction failures caught and logged (may be >1 per invocation)."
                        :labels [:reason]})
   (prometheus/counter :metabase-metabot/used-tables-extraction-dropped
                       {:description "Number of used-tables extraction tasks dropped because the background executor's queue was full."})
   (prometheus/counter :metabase-metabot/used-tables-extraction-timeouts
                       {:description "Number of used-tables extractions abandoned because they exceeded the extraction timeout."})
   (prometheus/histogram :metabase-metabot/used-tables-extraction-duration-ms
                         {:description "Duration in milliseconds of used-tables extraction."
                          ;; 1ms -> 30s
                          :buckets [1 5 10 25 50 100 250 500 1000 2500 5000 10000 30000]})
   ;; Tool executor: one fixed pool of 20 virtual threads, shared by every metabot conversation on the instance.
   ;; The gauges are refreshed at scrape time by the `pull-collector` in `metabase.metabot.self.core`. They sample
   ;; the pool, so they miss a burst between two scrapes. The wait histogram records every call.
   (prometheus/gauge :metabase-metabot/tool-executor-pool-size
                     {:description "Size of the metabot tool executor pool: the most tool calls that run at once."})
   (prometheus/gauge :metabase-metabot/tool-executor-active
                     {:description "Metabot tool calls running now."})
   (prometheus/gauge :metabase-metabot/tool-executor-queued
                     {:description "Metabot tool calls waiting for a free tool executor thread."})
   (prometheus/histogram :metabase-metabot/tool-executor-wait-ms
                         {:description (str "Time in milliseconds a metabot tool call waits for a free tool executor "
                                            "thread, from reaching the pool to start. Excludes the wait on earlier "
                                            "calls.")
                          ;; 10ms -> 1 minute. Every edge is one time series per instance, so the list is short.
                          :buckets [10 100 1000 10000 60000]})
   (prometheus/counter :metabase-metabot/sql-reference-checks
                       {:description (str "Reference checks of Metabot SQL, by outcome: `ran`, `skipped` (no table check "
                                          "ran: the caller turned it off, the dialect has none, a table tag, or SQL "
                                          "that does not compile; the card and snippet check can still have run), "
                                          "or `failed` (the check threw).")
                        :labels [:status]})
   ;; messaging metrics
   (prometheus/gauge :metabase-mq/queue-depth
                     {:description "Batch count per queue by status, across all queue backends."
                      :labels [:backend :channel :status]})
   (prometheus/counter :metabase-mq/queue-poll-results
                       {:description "Queue poll results by outcome, across all queue backends."
                        :labels [:backend :result]})
   (prometheus/counter :metabase-mq/batch-stale-recoveries
                       {:description "Batches recovered from stale processing state."
                        :labels [:backend :transport :channel]})
   (prometheus/counter :metabase-mq/batches-handled
                       {:description "Batches handled by status."
                        :labels [:transport :channel :status]})
   (prometheus/counter :metabase-mq/dedup-messages-dropped
                       {:description "Messages dropped by dedup before publishing."
                        :labels [:channel]})
   (prometheus/histogram :metabase-mq/handle-duration-ms
                         {:description "Duration in milliseconds to process a batch."
                          :labels [:transport :channel]
                          :buckets [1 5 10 50 100 500 1000 5000 10000 30000]})
   (prometheus/counter :metabase-mq/messages-published
                       {:description "Total messages published."
                        :labels [:transport :channel]})
   (prometheus/gauge :metabase-mq/publish-buffer-depth
                     {:description "Messages sitting in the publish buffer awaiting flush."
                      :labels [:channel]})
   (prometheus/counter :metabase-mq/messages-received
                       {:description "Individual messages delivered to handlers."
                        :labels [:transport :channel]})
   (prometheus/counter :metabase-mq/batches-retried
                       {:description "Queue batches that will be re-attempted, by `reason`"
                        :labels [:channel :reason]})
   (prometheus/counter :metabase-mq/batches-dropped
                       {:description "Queue batches permanently dropped by `reason`"
                        :labels [:channel :reason]})
   ;; release dashboard metrics
   (prometheus/counter :metabase-sync/failures
                       {:description "Number of sync operation failures."
                        :labels [:driver]})
   (prometheus/counter :metabase-sync/step-query-rows
                       {:description "Number of rows that the warehouse queries of sync steps returned."
                        :labels [:driver :step]})
   ;; its `_count` is the number of queries, so there is no counter of its own for them
   (prometheus/histogram :metabase-sync/step-query-duration-ms
                         {:description "Duration in milliseconds of each warehouse query of a sync step, to the end of its rows."
                          :labels [:driver :step]
                          :buckets [1000 30000 300000]})
   (prometheus/counter :metabase-sync/catalog-reads
                       {:description "Number of catalog reads (tables, fields, indexes, nested fields) that sync made."
                        :labels [:driver :read]})
   (prometheus/counter :metabase-sync/catalog-read-ms
                       {:description "Total duration in milliseconds of the catalog reads that sync made."
                        :labels [:driver :read]})
   (prometheus/counter :metabase-api/unhandled-errors
                       {:description "Number of unhandled API errors (500s without explicit status code)."})
   (prometheus/counter :metabase-frontend/errors
                       {:description "Number of frontend errors reported by the browser."
                        :labels [:type]})
   (prometheus/counter :metabase-frontend/analytics-events-dropped
                       {:description "Number of frontend analytics events dropped before being POSTed to the backend, because the client-side buffer was full."})
   (prometheus/counter :metabase-export/errors
                       {:description "Number of errors during data export."
                        :labels [:format]})
   ;; experiment metrics
   (prometheus/counter :experiment/runs-total
                       {:description "Number of experiment candidate runs."
                        :labels [:experiment]})
   (prometheus/counter :experiment/matches-total
                       {:description "Number of experiment runs where control and candidate matched."
                        :labels [:experiment]})
   (prometheus/counter :experiment/mismatches-total
                       {:description "Number of experiment runs where control and candidate differed."
                        :labels [:experiment]})
   (prometheus/counter :experiment/errors-total
                       {:description "Number of experiment runs where the candidate threw."
                        :labels [:experiment]})
   (prometheus/counter :experiment/control-duration-ms
                       {:description "Cumulative duration in milliseconds of experiment control code path."
                        :labels [:experiment]})
   (prometheus/counter :experiment/candidate-duration-ms
                       {:description "Cumulative duration in milliseconds of experiment candidate code path."
                        :labels [:experiment]})
   (prometheus/counter :experiment/candidate-error-duration-ms
                       {:description "Cumulative duration in milliseconds of experiment candidate code path when it threw."
                        :labels [:experiment]})
   ;; security center metrics
   (prometheus/gauge :metabase-security-center/last-sync-timestamp-seconds
                     {:description "Unix timestamp (seconds since epoch) of the last successful Security Center."})
   (prometheus/gauge :metabase-security-center/vulnerable-advisories
                     {:description "Number of advisories where this Metabase instance is potentially affected."
                      :labels [:severity :acknowledged]})
   (prometheus/gauge :metabase-security-center/health-checks
                     {:description "1 when the Security Center health check last had this status, else 0."
                      :labels [:check_id :severity :status]})
   (prometheus/gauge :metabase-security-center/health-checks-last-run-timestamp-seconds
                     {:description "Unix timestamp (seconds since epoch) of the last background run of the Security Center health checks."})
   ;; metaplow analytics metrics
   (prometheus/counter :metabase-metaplow/errors
                       {:description "Metaplow event pipeline errors by stage."
                        :labels [:stage]})
   (prometheus/counter :metabase-metaplow/events-sent
                       {:description "Total Metaplow events successfully delivered to the collector."})
   ;; Refreshed at scrape time by the `pull-collector` in `metabase.analytics.metaplow`.
   (prometheus/gauge :metabase-metaplow/queue-depth
                     {:description "Number of Metaplow events currently waiting in the send queue."})
   (prometheus/gauge :metabase-metaplow/active-workers
                     {:description "Number of Metaplow events currently being sent."})
   ;; Not labelled by source address: the relays are anonymous and public, so the caller would pick the label value.
   (prometheus/counter :metabase-analytics-relay/rejected
                       {:description "Public telemetry relay requests rejected without forwarding, by relay and reason."
                        :labels [:relay :reason]})
   (prometheus/gauge :metabase-memoize/cache-size
                     {:description "Number of entries currently held in a monitored in-memory memoization cache."
                      :labels [:cache]})])

(defn- quartz-collectors
  []
  [(prometheus/counter :metabase-tasks/quartz-tasks-executed
                       {:description "How many tasks this metabase instance has executed by job-name and status"
                        :labels [:status :job-name]})
   (prometheus/gauge :metabase-tasks/quartz-tasks-states
                     {:description "How many tasks are in a given state in the entire quartz cluster"
                      :labels [:state]})])

(def c3p0-gauge-labels
  "The labels of every c3p0 gauge family: the pool name, so each family has one series per pool."
  ["database"])

(def c3p0-gauges
  "The gauge family for each c3p0 pool stat, by stat key.
  Each one has the labels in [[c3p0-gauge-labels]]."
  {:maxPoolSize        {:label       "c3p0_max_pool_size"
                        :description "C3P0 Max pool size"}
   :minPoolSize        {:label       "c3p0_min_pool_size"
                        :description "C3P0 Minimum pool size"}
   :numConnections     {:label       "c3p0_num_connections"
                        :description "C3P0 Number of connections"}
   :numIdleConnections {:label       "c3p0_num_idle_connections"
                        :description "C3P0 Number of idle connections"}
   :numBusyConnections {:label       "c3p0_num_busy_connections"
                        :description "C3P0 Number of busy connections"}

   :numThreadsAwaitingCheckoutDefaultUser
   {:label       "c3p0_num_threads_awaiting_checkout_default_user"
    :description "C3P0 Number of threads awaiting checkout"}})

(defn collectors
  "New collectors for every metric declared here.
  The c3p0 collector builds the [[c3p0-gauges]] itself, at scrape time."
  []
  (concat (jvm-collectors)
          (jetty-collectors)
          (product-collectors)
          (quartz-collectors)))
