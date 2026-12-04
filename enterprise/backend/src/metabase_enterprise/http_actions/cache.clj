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
   (com.google.common.util.concurrent ExecutionError UncheckedExecutionException)
   (java.nio.charset StandardCharsets)
   (java.time Duration Instant)
   (java.util Base64)
   (java.util.concurrent Callable ExecutionException)))

(set! *warn-on-reflection* true)

(def ^:private cache-name
  "The name of this cache in `Cache-Status` (RFC 9211)."
  "metabase-http-action")

(def ^:private max-result-bytes
  "The JSON of the largest result kept."
  1048576)

(def ^:private entry-overhead-bytes
  "What an entry weighs beyond its result's JSON."
  512)

(def ^:private budget-bytes
  "The most a node's store weighs."
  (* 64 1024 1024))

;;; ---------------------------------------------------- The key -----------------------------------------------------

(def ^:private hmac-key
  "The key of the digests, made once per process and kept only in memory: a digest that leaks without it, as in a log
  line or a metric label, can't be tested offline against a guessed secret. Neither may ever hold a digest."
  (system/mutable-component-handle ::hmac-key #(nonce/random-bytes 32)))

(defn- canonical
  "`v` with every map's keys as text, sorted, so that two equal values encode the same: a plain `sort` of keys would
  throw on a map holding both keyword and string keys."
  [v]
  (cond
    (map? v)        (into (sorted-map) (map (fn [[k x]] [(u/qualified-name k) (canonical x)])) v)
    (sequential? v) (mapv canonical v)
    (keyword? v)    (u/qualified-name v)
    :else           v))

(defn- sorted-json ^bytes [v]
  (.getBytes ^String (json/encode (canonical v)) StandardCharsets/UTF_8))

(defn cache-key
  "The key of a call of the HTTP action with `action-id` that sends `rendered`, a request
  [[metabase-enterprise.http-request.core/render-request]] returns, and maps its answer with `response`, the definition's resolved
  response, its TTL included: the action id and an HMAC-SHA256 of the method, the URL with its query, every header sent
  but the identity, the content type, the body, `response` and `scope`, who calls as the upstream may tell them apart.

  Secrets and env values are in it through `rendered`, so a new value misses at once, and the digest keeps none."
  [action-id rendered response scope]
  [action-id
   (codecs/bytes->hex
    (mac/hash (sorted-json [(name (:method rendered))
                            (:url rendered)
                            ;; names equal ignoring case are refused at save, so lower-casing merges none
                            (sort (map (fn [[k v]] [(u/lower-case-en k) v])
                                       (http-request/request-headers rendered nil)))
                            (:content-type rendered)
                            (some-> (:body-bytes rendered) u/encode-base64-bytes)
                            response
                            scope])
              {:key @hmac-key :alg :hmac+sha256}))])

(defn identity-claims
  "The claims of `token`, the JWT a call sends as the user's identity, but for `jti`, `iat` and `exp`, which are new on
  each call: who the user is, their groups and tenant, and the app and action that call. Its payload is read without
  checking the signature, as this node has just signed it."
  [^String token]
  (-> (.decode (Base64/getUrlDecoder) ^String (second (str/split token #"\.")))
      (String. StandardCharsets/UTF_8)
      json/decode
      (dissoc "jti" "iat" "exp")))

;;; --------------------------------------------------- The store ----------------------------------------------------

(defn now-nanos
  "The clock of the entries' ages and TTLs, of the store's own expiry and of the upstream holds of
  [[metabase-enterprise.http-actions.impl]]: monotonic, so a step of the wall clock never makes an age negative."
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

(defn- kept?
  "Whether the store holds `entry`, or did: its weigher marks each entry it stores, which a load whose result a
  superuser's fresh result replaced meanwhile never is, nor one over 1 MiB."
  [{:keys [kept]}]
  (true? (deref kept 0 nil)))

(defn new-store
  "A cache of at most `max-bytes` of entries, the 64 MiB of a node's store by default,
  `{:bytes :stored-nanos :stored-at :kept}`, the least recently used out first, each kept for at most
  [[http-request.schema/max-cache-ttl-seconds]] on [[now-nanos]].

  An entry weighs its result's JSON plus 512 bytes, and one whose result is over 1 MiB weighs `Integer/MAX_VALUE`, so
  the store drops it as soon as it is stored without evicting any other, and the callers of its load still get it.
  The weigher delivers `true` to the `:kept` promise of each other entry it stores."
  (^Cache []
   (new-store {:max-bytes budget-bytes}))
  (^Cache [{:keys [max-bytes]}]
   (.. (CacheBuilder/newBuilder)
       ;; one segment, so that the budget and the order of eviction hold for the whole store, not per segment
       (concurrencyLevel 1)
       (maximumWeight max-bytes)
       (weigher (reify Weigher
                  (weigh [_ _k entry]
                    (if (oversize? entry)
                      Integer/MAX_VALUE
                      (do (deliver (:kept entry) true)
                          (int (weight entry)))))))
       (expireAfterWrite (Duration/ofSeconds http-request.schema/max-cache-ttl-seconds))
       (ticker (proxy [Ticker] []
                 (read [] (now-nanos))))
       (removalListener (reify RemovalListener
                          (onRemoval [_ notification]
                            (let [notification ^RemovalNotification notification]
                              ;; a result never stored, as one over 1 MiB, which counts as a lookup's outcome, is no
                              ;; eviction
                              (when (kept? (.getValue notification))
                                (analytics.interface/inc!
                                 :metabase-http-action/cache-evictions
                                 {:cause (u/lower-case-en (.name (.getCause notification)))}))))))
       (build))))

(def ^:private store
  "The [[new-store]] of this node. Plain state, not a running resource: a Guava cache runs no thread of its own, as it
  cleans up within its reads and writes, so nothing needs stopping."
  (system/mutable-component-handle ::store new-store))

(defn store-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the result store of this node, a
  [[new-store]]."
  []
  store)

(defn- store-bytes
  "What the entries `cache` holds weigh."
  [^Cache cache]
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
   :stored-at    stored-at
   :kept         (promise)})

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
  "What [[fetch!]] answers for a call whose result `load!` loaded, or that joined such a load: `outcome`, and whether
  its `entry` is kept, which the call that loaded it settles once the store has taken it or not."
  [result entry outcome]
  (let [stored? (true? (deref (:kept entry) 10000 false))]
    (count-lookup! (cond
                     (= :joined outcome) "joined"
                     stored?             "miss"
                     :else               "oversize"))
    {:result result :age-seconds 0 :outcome outcome :stored? stored?}))

(defn- unwrapped
  "The error of a load, which Guava wraps in an `ExecutionException`, `UncheckedExecutionException` or
  `ExecutionError` for the loading caller and for each caller that waited on it."
  ^Throwable [^Throwable e]
  (if (and (some #(instance? % e) [ExecutionException UncheckedExecutionException ExecutionError])
           (ex-cause e))
    (ex-cause e)
    e))

(defn- load-or-join
  "The entry of `k` in `cache` once a load of it is done: `[entry [result]]` when `load-entry` ran in this thread,
  `[entry nil]` when another call's load made it. The call that loaded settles whether the store kept it."
  [^Cache cache k load-entry]
  (let [own   (volatile! nil)
        entry (try
                (.get cache k (reify Callable
                                (call [_]
                                  (let [[result entry] (load-entry)]
                                    (vreset! own [result])
                                    entry))))
                (catch Throwable e
                  (throw (unwrapped e))))]
    (when @own
      (deliver (:kept entry) false))
    [entry @own]))

(defn fetch!
  "The result of a call whose key is `k`, from the stored entry when one younger than `ttl-seconds` was stored at or
  after `invalidated-at`, nil for never, and otherwise from `load!`, which returns the result, and which runs at most
  once per key at a time on this node. Answers `{:result :age-seconds :outcome :stored?}`:

  - `:outcome` is `:hit` for a stored entry, `:miss` for a call that ran `load!`, `:joined` for one that got the result
    of a load that another call ran, and `:fresh` when `fresh?`, which skips the entry and stores the new result
  - `:age-seconds` is the whole seconds since the entry was stored, rounded up, for a hit, and 0 otherwise
  - `:stored?` is whether the result is kept, which one over 1 MiB isn't, nor one that a superuser's fresh result
    replaced while it loaded

  Each call that the stored entry doesn't answer runs `on-miss!` first, in its own thread, so its error, as a 429,
  reaches only that call. The error of `load!` reaches every call that waited on it, and nothing is stored. A call that
  gets another call's result that isn't fresh by the rules above, as one whose load began before `invalidated-at`,
  drops it and loads once more."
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
            (deliver (:kept entry) false)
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
            (let [[entry own :as joined] (load-or-join cache k load-entry)
                  [entry own]            (if (or own (fresh-entry? entry ttl-seconds invalidated-at))
                                           joined
                                           (do (.remove (.asMap cache) k entry)
                                               (load-or-join cache k load-entry)))]
              (if own
                (loaded (first own) entry :miss)
                (loaded (entry-result entry) entry :joined)))))))))

(defn- cache-status
  "The `Cache-Status` (RFC 9211) of a result that [[fetch!]] answered with `outcome`, `stored?` and `age-seconds`, of an
  action whose TTL is `ttl-seconds`."
  [{:keys [outcome stored? age-seconds]} ttl-seconds]
  (str/join "; " (if (= :hit outcome)
                   [cache-name "hit" (str "ttl=" (- ttl-seconds age-seconds))]
                   (cond-> [cache-name (if (= :fresh outcome) "fwd=request" "fwd=miss")]
                     stored?             (conj "stored" (str "ttl=" ttl-seconds))
                     (= :joined outcome) (conj "collapsed")))))

(defn marked-result
  "The result of `fetched`, what [[fetch!]] answered for a call of an action whose TTL is `ttl-seconds`, with its age,
  that TTL and its `Cache-Status` in its metadata, for [[cache-headers]]."
  [{:keys [result age-seconds] :as fetched} ttl-seconds]
  (vary-meta result assoc
             ::age-seconds  age-seconds
             ::ttl-seconds  ttl-seconds
             ::cache-status (cache-status fetched ttl-seconds)))

(defn cache-headers
  "The headers that answer `result`, the result of a call of an HTTP action that caches, as [[marked-result]] marks it:
  `X-Metabase-Result-Age`, `X-Metabase-Result-TTL` and `Cache-Status`; nil for any other result."
  [result]
  (let [{::keys [age-seconds ttl-seconds cache-status]} (meta result)]
    (when cache-status
      {"X-Metabase-Result-Age" (str age-seconds)
       "X-Metabase-Result-TTL" (str ttl-seconds)
       "Cache-Status"          cache-status})))
