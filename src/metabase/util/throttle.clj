(ns metabase.util.throttle
  "Helpers for `throttle.core`: a throttler per key, and turning throttle exceptions into HTTP 429 responses."
  (:require
   [clojure.string :as str]
   [throttle.core :as throttle])
  (:import
   (clojure.lang ExceptionInfo)
   (com.google.common.cache Cache CacheBuilder)
   (java.time Duration)))

(set! *warn-on-reflection* true)

(defn now-ms
  "Return the monotonic clock reading in milliseconds that `throttle.core` timestamps attempts with."
  []
  (quot (System/nanoTime) 1000000))

(defn throttle-exception?
  "True when `e` is a throttle-limit exception thrown by `throttle.core`."
  [^ExceptionInfo e]
  (str/starts-with? (ex-message e) "Too many attempts!"))

(defn retry-after-seconds
  "The seconds the throttle exception `e` says to wait, at least 1, or nil when it names none."
  [^ExceptionInfo e]
  ;; `throttle.core` rounds the wait to the nearest second, so it says 0 in the last half second, and a client that
  ;; obeys that retries at once and is refused again
  (some->> (ex-message e) (re-find #"(\d+) seconds") second parse-long (max 1)))

(defn throttle-response
  "Build a 429 Ring response from a throttle exception, extracting Retry-After when available.
   `body` is the response `:body` (callers build whatever shape their endpoint wants)."
  [^ExceptionInfo e body]
  (let [retry-seconds (retry-after-seconds e)]
    (cond-> {:status  429
             :headers {"Content-Type" "application/json"}
             :body    body}
      retry-seconds (assoc-in [:headers "Retry-After"] (str retry-seconds)))))

(defn make-per-key-throttler
  "A throttle that keeps a `throttle.core` throttler for each key, made with `exception-field-key` and `options` as
  [[throttle/make-throttler]] takes them, so that [[check-per-key]] walks the attempts of its own key only. One
  throttler keeps the attempts of every key in one list, which each check walks. A key's throttler is dropped once it
  has gone unchecked for twice its `:attempt-ttl-ms`, by when it holds no attempt."
  [exception-field-key & {:as options}]
  (let [new-throttler #(throttle/make-throttler exception-field-key options)]
    {:throttlers    (.. (CacheBuilder/newBuilder)
                        (expireAfterAccess (Duration/ofMillis (* 2 (:attempt-ttl-ms (new-throttler)))))
                        (build))
     :new-throttler new-throttler}))

(defn check-per-key
  "[[throttle/check]] `k` against its own throttler in `per-key-throttler`, which [[make-per-key-throttler]] made."
  [{:keys [^Cache throttlers ^Callable new-throttler]} k]
  (throttle/check (.get throttlers k new-throttler) k))
