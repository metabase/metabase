(ns ^{:instrument/args true} metabase.query-processor.middleware.cache-backend.db
  (:require
   [java-time.api :as t]
   [metabase.cache.models.query-cache :as query-cache]
   [metabase.lib.schema :as lib.schema]
   [metabase.premium-features.core :refer [defenterprise-schema]]
   [metabase.query-processor.middleware.cache-backend.interface :as i]
   [metabase.util.date-2 :as u.date]
   [metabase.util.encryption :as encryption]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   ;; the QueryCache table belongs to this backend; the QP rule is about reading metadata
   ^{:clj-kondo/ignore [:discouraged-namespace]}
   [toucan2.core :as t2])
  (:import
   (java.io ByteArrayInputStream)))

(set! *warn-on-reflection* true)

(mu/defn- cache-entry
  "`row-fn` applied to the results and updated-at of the QueryCache entry for `query-hash`, or nil."
  [row-fn     :- fn?
   query-hash :- bytes?]
  (t2/select-one-fn row-fn [:model/QueryCache :results :updated_at] :query_hash query-hash))

(defn- ms-ago [n]
  (u.date/add (t/offset-date-time) :millisecond (- n)))

(defn- seconds-ago [n]
  (ms-ago (long (* 1000 n))))

(defmulti results-as-bytes
  "Handles converting the results db column into a byte array"
  {:arglists '([cached])}
  (comp type :results))

(defmethod results-as-bytes java.sql.Blob
  [{:keys [^java.sql.Blob results]}]
  (.getBytes results 1 (int (.length results))))

;; MySQL/Mariadb/Postgresql return a byte array
(defmethod results-as-bytes :default
  [{:keys [results]}]
  results)

(mu/defn select-latest-cache-entry
  "The most recent cache entry for `query-hash` *regardless of TTL* (`query_hash` is the PK, so there's at most one):
  `{:results <raw bytes>, :updated-at <timestamp>}`, or nil if there's no entry. The caller compares `:updated-at`
  against the strategy's freshness boundary to decide whether to serve the entry, serve it stale while refreshing, or
  recompute (see [[strategy->invalidated-at]]).

  Reads the `results` blob *inside* the query reduction (via `select-one-fn`): an H2 `JdbcBlob` is only valid while
  its result set is open, so materializing the row first and reading the blob afterwards throws \"object is already
  closed\"."
  [query-hash :- bytes?]
  (cache-entry (fn [row]
                 {:results    (results-as-bytes row)
                  :updated-at (:updated_at row)})
               query-hash))

(mu/defn invalidated-at-ttl
  "Freshness boundary for a `:ttl` strategy: cache entries with `updated_at` older than this are stale. Returns nil when
  the strategy is missing `:avg-execution-ms` (so a TTL can't be computed and nothing should be served from cache)."
  [strategy :- ::lib.schema/cache-strategy]
  (when-let [avg-execution-ms (:avg-execution-ms strategy)]
    ;; `:multiplier` can be fractional, so round to whole milliseconds (`ms-ago`/`u.date/add` want an integer)
    (let [boundary (ms-ago (long (* (:multiplier strategy) avg-execution-ms)))]
      (if-let [invalidated-at (:invalidated-at strategy)]
        (t/max boundary invalidated-at)
        boundary))))

(defenterprise-schema strategy->invalidated-at :- [:maybe [:fn {:error/message "a java.time value"}
                                                           #(instance? java.time.temporal.Temporal %)]]
  "Freshness boundary timestamp for `strategy`: cache entries with `updated_at` strictly older than this are stale and
  must be refreshed. Returns nil when nothing can be served from cache for this strategy (e.g. on OSS for a non-`:ttl`
  strategy). EE overrides this to also handle `:duration` and `:schedule`."
  metabase-enterprise.cache.strategies
  [strategy :- ::lib.schema/cache-strategy]
  (when (= :ttl (:type strategy))
    (invalidated-at-ttl strategy)))

(def ^:private lease-free-sentinel
  "Substituted (via COALESCE) for a NULL `refresh_started_at` so that 'no refresh in progress' counts as a free lease.
  Any timestamp older than every realistic lease cutoff works."
  (t/offset-date-time "1970-01-01T00:00Z"))

(mu/defn try-acquire-refresh-lease! :- :boolean
  "Atomically claim, across processes, the right to recompute the expired entry for `query-hash`, via a conditional
  UPDATE on `refresh_started_at`. Returns true iff this process won the lease (and so should recompute); false means
  another process is already refreshing it (and we should serve stale instead). A lease older than `lease-ms` is
  considered abandoned (e.g. the claimer crashed) and can be taken over.

  Updates the raw table, not the `:model/QueryCache` model: the model's `:hook/updated-at-timestamped?` before-update
  hook makes toucan2 run a non-atomic SELECT-then-UPDATE-by-PK, which would move the conditional lease check into the
  SELECT and let two processes both win. The raw table keeps this a single atomic conditional UPDATE, which also means
  the hook does not run -- so `updated_at` is left alone. That is intentional: `updated_at` means \"when the results
  blob was last written\", read that way by [[cache-fresh?]], [[purge-old-cache-entries!]], and the EE refresh
  scheduler; bumping it here would let a crashed refresh silently extend the row's freshness (#76856)."
  [query-hash :- bytes?
   lease-ms   :- :int]
  (pos? (query-cache/claim-refresh-lease! query-hash lease-free-sentinel (ms-ago lease-ms) (t/offset-date-time))))

(mu/defn delete-entry!
  "Delete the cache entry for `query-hash`, if one exists. Deleting the row also releases any held refresh lease, so
  after a refresh fails to save new results the outdated blob is neither served stale to lease losers nor treated as
  fresh for the rest of its window. Never throws: this runs during query result reduction, and a failed cleanup
  shouldn't fail a query that already ran successfully."
  [^bytes query-hash :- bytes?]
  (try
    (query-cache/delete-query-caches! [query-hash])
    (catch Throwable e
      (log/errorf "Error deleting outdated cache entry: %s" (ex-message e))))
  nil)

(defn- purge-old-cache-entries!
  "Delete any cache entries that are older than the global max age `max-cache-entry-age-seconds` (currently 3 months)."
  [max-age-seconds]
  {:pre [(number? max-age-seconds)]}
  (log/trace "Purging old cache entries.")
  (try
    (query-cache/delete-query-caches-for-cleanup! (seconds-ago max-age-seconds))
    (catch Throwable e
      (log/errorf "Error purging old cache entries: %s" (ex-message e))))
  nil)

(defn- save-results!
  "Save the `results` of query with `query-hash`, updating an existing QueryCache entry if one already exists, otherwise
  creating a new entry."
  [^bytes query-hash ^bytes results]
  (log/debugf "Caching results for query with hash %s." (pr-str (i/short-hex-hash query-hash)))
  (let [final-results (encryption/maybe-encrypt-for-stream results)
        timestamp     (t/offset-date-time)]
    (try
      (query-cache/upsert-query-cache! query-hash timestamp final-results)
      (catch Throwable e
        (log/errorf "Error saving query results to cache: %s" (ex-message e))))
    nil))

(defmethod i/cache-backend :db
  [_]
  (reify i/CacheBackend
    (cached-results [_ query-hash respond]
      (if-let [{:keys [results updated-at]} (select-latest-cache-entry query-hash)]
        (with-open [is (encryption/maybe-decrypt-stream (ByteArrayInputStream. results))]
          (respond is updated-at))
        (respond nil nil)))

    (save-results! [_ query-hash is]
      (save-results! query-hash is)
      nil)

    (purge-old-entries! [_ max-age-seconds]
      (purge-old-cache-entries! max-age-seconds))

    (delete-entry! [_ query-hash]
      (delete-entry! query-hash))

    (try-acquire-refresh-lease! [_ query-hash lease-ms]
      (try-acquire-refresh-lease! query-hash lease-ms))))
