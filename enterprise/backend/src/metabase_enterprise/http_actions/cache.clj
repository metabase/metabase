(ns metabase-enterprise.http-actions.cache
  "The result cache of HTTP actions that declare one: the projected result of each success, kept in memory on each node
  under a key that covers everything the upstream sees, for the action's TTL, one load per key at a time. It shares
  nothing with the query cache: no `query_cache` row, no `cache_hash`."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.mac :as mac]
   [buddy.core.nonce :as nonce]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase-enterprise.http-request.schema :as http-request.schema]
   [metabase.analytics-interface.core :as analytics.interface]
   [metabase.analytics.core :as analytics]
   [metabase.global-system.system :as system]
   [metabase.util :as u]
   [metabase.util.json :as json])
  (:import
   (com.google.common.base Ticker)
   (com.google.common.cache Cache CacheBuilder RemovalListener RemovalNotification Weigher)
   (com.google.common.util.concurrent UncheckedExecutionException)
   (java.nio.charset StandardCharsets)
   (java.time Duration Instant)
   (java.util.concurrent Callable)))

(set! *warn-on-reflection* true)

(def ^:private cache-name
  "The name of this cache in `Cache-Status` (RFC 9211)."
  "metabase-http-action")

(def ^:private max-result-bytes 1048576)

(def ^:private entry-overhead-bytes 512)

(def ^:private budget-bytes (* 64 1024 1024))

;;; ---------------------------------------------------- The key -----------------------------------------------------

(def ^:private hmac-key
  "The key of the digests, made once per process and kept only in memory: a digest that leaks without it, as in a log
  line or a metric label, can't be tested offline against a guessed secret. Neither may ever hold a digest."
  (system/mutable-component-handle ::hmac-key #(nonce/random-bytes 32)))

(defn cache-key
  "The key of a call of the HTTP action with `action-id` that sends `rendered`, as
  [[metabase-enterprise.http-request.core/render-request]] returns it, maps its answer with `response`, and is made by
  `scope`: the action id and an HMAC-SHA256 of all of it but the identity. Secrets are in it through `rendered`, so a
  new value misses at once, and the digest keeps none."
  [action-id rendered response scope]
  [action-id
   (codecs/bytes->hex
    (mac/hash (json/encode [(name (:method rendered))
                            (:url rendered)
                            ;; names equal ignoring case are refused at save, so lower-casing merges none
                            (sort (map (fn [[k v]] [(u/lower-case-en k) v])
                                       (http-request/request-headers rendered nil)))
                            (:content-type rendered)
                            (some-> (:body-bytes rendered) u/encode-base64-bytes)
                            response
                            scope])
              {:key @hmac-key :alg :hmac+sha256}))])

;;; --------------------------------------------------- The store ----------------------------------------------------

(defn now-nanos
  "The monotonic clock of the entries' ages and TTLs, of the store's own expiry and of the upstream holds of
  [[metabase-enterprise.http-actions.limits]]."
  []
  (System/nanoTime))

(defn- now-instant
  "The wall clock, read only to compare a store time with an action's `cache_invalidated_at`, which another node may
  have set."
  ^Instant []
  (Instant/now))

(defn- oversize? [{:keys [^bytes bytes]}]
  (> (alength bytes) max-result-bytes))

(defn- weight [{:keys [^bytes bytes]}]
  (+ (alength bytes) entry-overhead-bytes))

(defn new-store
  "A cache of at most `max-bytes` of entries, 64 MiB by default, `{:bytes :stored-nanos :stored-at}`, the least
  recently used out first, each kept for at most [[http-request.schema/max-cache-ttl-seconds]] on [[now-nanos]]. One
  whose result is over 1 MiB weighs `Integer/MAX_VALUE`, so the store drops it at once without evicting any other."
  ^Cache [& {:keys [max-bytes] :or {max-bytes budget-bytes}}]
  (.. (CacheBuilder/newBuilder)
      ;; one segment, so that the budget and the order of eviction hold for the whole store, not per segment
      (concurrencyLevel 1)
      (maximumWeight max-bytes)
      (weigher (reify Weigher
                 (weigh [_ _k entry]
                   (if (oversize? entry) Integer/MAX_VALUE (int (weight entry))))))
      (expireAfterWrite (Duration/ofSeconds http-request.schema/max-cache-ttl-seconds))
      (ticker (proxy [Ticker] []
                (read [] (now-nanos))))
      (removalListener (reify RemovalListener
                         (onRemoval [_ notification]
                           (let [notification ^RemovalNotification notification]
                             ;; a result over 1 MiB, never kept, counts as a lookup's outcome, not as an eviction
                             (when-not (oversize? (.getValue notification))
                               (analytics.interface/inc!
                                :metabase-http-action/cache-evictions
                                {:cause (u/lower-case-en (.name (.getCause notification)))}))))))
      (build)))

(def ^:private store
  "The [[new-store]] of this node. Plain state, not a running resource: a Guava cache runs no thread of its own, as it
  cleans up within its reads and writes, so nothing needs stopping."
  (system/mutable-component-handle ::store new-store))

(defn- store-bytes [^Cache cache]
  (transduce (comp (remove oversize?) (map weight)) + 0 (.values (.asMap cache))))

(defmethod analytics/pull-collector ::store-size [_]
  {:min-interval-s 60
   :f              (fn []
                     (let [^Cache cache @store]
                       ;; drops what has expired, so that neither gauge counts it
                       (.cleanUp cache)
                       (analytics.interface/set-gauge! :metabase-http-action/cache-entries (.size cache))
                       (analytics.interface/set-gauge! :metabase-http-action/cache-bytes (store-bytes cache))))})

;;; --------------------------------------------------- Lookups ------------------------------------------------------

(defn- new-entry [result stored-nanos stored-at]
  {:bytes        (.getBytes ^String (json/encode result) StandardCharsets/UTF_8)
   :stored-nanos stored-nanos
   :stored-at    stored-at})

(defn- entry-result
  "The result `entry` keeps, as the load returned it: keyword keys at the top, string keys below."
  [{:keys [^bytes bytes]}]
  (update-keys (json/decode (String. bytes StandardCharsets/UTF_8)) keyword))

(defn- age-seconds
  "The whole seconds since `entry` was stored, rounded up, never below 0."
  [{:keys [stored-nanos]}]
  (max 0 (long (Math/ceil (/ (- (now-nanos) stored-nanos) 1e9)))))

(defn- fresh-entry?
  "Whether `entry` is younger than `ttl-seconds` and wasn't stored before `invalidated-at`, nil for never. An entry is
  stamped when its load begins, so one that loaded for longer than `ttl-seconds` is already stale."
  [{:keys [stored-nanos ^Instant stored-at]} ttl-seconds invalidated-at]
  (and (< (- (now-nanos) stored-nanos) (* ttl-seconds 1000000000))
       (not (and invalidated-at (.isBefore stored-at (t/instant invalidated-at))))))

(defn- count-lookup! [outcome]
  (analytics.interface/inc! :metabase-http-action/cache-lookups {:outcome outcome}))

(defn- loaded
  "What [[fetch!]] answers for a call with `outcome` whose result `load!` loaded into `entry`."
  [result entry outcome]
  (let [stored? (not (oversize? entry))]
    (count-lookup! (cond
                     (= :joined outcome) "joined"
                     stored?             "miss"
                     :else               "oversize"))
    {:result result :age-seconds 0 :outcome outcome :stored? stored?}))

(defn- load-or-join
  "The entry of `k` in `cache` once a load of it is done: `[entry [result]]` when `load-entry` ran in this thread,
  `[entry nil]` when another call's load made it."
  [^Cache cache k load-entry]
  (let [own   (volatile! nil)
        entry (try
                (.get cache k (reify Callable
                                (call [_]
                                  (let [[result entry] (load-entry)]
                                    (vreset! own [result])
                                    entry))))
                ;; the error of a load, an `ex-info`, which Guava wraps for the caller that loaded and each that waited
                (catch UncheckedExecutionException e
                  (throw (ex-cause e))))]
    [entry @own]))

(defn fetch!
  "The result of a call whose key is `k`: from the stored entry when one younger than `ttl-seconds` was stored at or
  after `invalidated-at`, nil for never, unless `fresh?`; otherwise from `load!`, which runs at most once per key at a
  time on this node, every call that waits on it getting its result or error. Each call the entry doesn't answer runs
  `on-miss!` first, in its own thread, so its error, as a 429, reaches only that call. Answers `{:result :age-seconds
  :outcome :stored?}`: `:outcome` is `:hit`, `:miss`, `:joined` or `:fresh`, and `:stored?` false over 1 MiB."
  [k ttl-seconds {:keys [fresh? invalidated-at on-miss!]} load!]
  (let [^Cache cache @store
        load-entry   (fn []
                       (let [stored-nanos (now-nanos)
                             stored-at    (now-instant)
                             result       (load!)]
                         [result (new-entry result stored-nanos stored-at)]))]
    (if fresh?
      (do (on-miss!)
          (let [[result entry] (load-entry)]
            (.put cache k entry)
            (loaded result entry :fresh)))
      (let [found (.getIfPresent cache k)]
        (if (and found (fresh-entry? found ttl-seconds invalidated-at))
          (do (count-lookup! "hit")
              {:result (entry-result found) :age-seconds (age-seconds found) :outcome :hit :stored? true})
          (do
            ;; only this entry: a load that finished meanwhile stays
            (when found
              (.remove (.asMap cache) k found))
            (on-miss!)
            (let [[entry own] (load-or-join cache k load-entry)]
              (if own
                (loaded (first own) entry :miss)
                (loaded (entry-result entry) entry :joined)))))))))

(defn- cache-status
  "The `Cache-Status` (RFC 9211) of `fetched`, what [[fetch!]] answered, for an action whose TTL is `ttl-seconds`."
  [{:keys [outcome stored? age-seconds]} ttl-seconds]
  (str/join "; " (if (= :hit outcome)
                   [cache-name "hit" (str "ttl=" (- ttl-seconds age-seconds))]
                   (cond-> [cache-name (if (= :fresh outcome) "fwd=request" "fwd=miss")]
                     stored?             (conj "stored" (str "ttl=" ttl-seconds))
                     (= :joined outcome) (conj "collapsed")))))

(defn marked-result
  "The result of `fetched`, what [[fetch!]] answered for an action whose TTL is `ttl-seconds`, with the headers that
  answer it in its metadata, under `::headers`."
  [{:keys [result age-seconds] :as fetched} ttl-seconds]
  (vary-meta result assoc ::headers {"X-Metabase-Result-Age" (str age-seconds)
                                     "X-Metabase-Result-TTL" (str ttl-seconds)
                                     "Cache-Status"          (cache-status fetched ttl-seconds)}))
