(ns metabase-enterprise.http-actions.limits
  "What keeps a user, and the services HTTP actions call, from being flooded: a throttle on every call. Its refusal is a
  429 `too-many-requests`, whose `:retry-after` the endpoint answers as a `Retry-After` header."
  (:require
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.api.common :as api]
   [metabase.global-system.system :as system]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.throttle :as u.throttle]
   [throttle.core :as throttle])
  (:import
   (clojure.lang ExceptionInfo)
   (com.google.common.cache Cache CacheBuilder)
   (java.time Duration)))

(set! *warn-on-reflection* true)

(defn- per-key-throttler
  "A `throttle.core` throttler per key, made with `exception-field-key` and `options` as [[throttle/make-throttler]]
  takes them, since one throttler keeps every key's attempts in one list that each check walks. A key's throttler is
  dropped once unchecked for twice its `:attempt-ttl-ms`, when it holds no attempt."
  [exception-field-key & {:as options}]
  (let [new-throttler #(throttle/make-throttler exception-field-key options)]
    {:throttlers    (.. (CacheBuilder/newBuilder)
                        (expireAfterAccess (Duration/ofMillis (* 2 (:attempt-ttl-ms (new-throttler)))))
                        (build))
     :new-throttler new-throttler}))

(defn- check-per-key
  "[[throttle/check]] `k` against its own throttler in `per-key`, which [[per-key-throttler]] made."
  [{:keys [^Cache throttlers ^Callable new-throttler]} k]
  (throttle/check (.get throttlers k new-throttler) k))

(defn- per-user
  "A throttle of at most `threshold` calls per user in any minute."
  [threshold]
  (per-key-throttler :user-id :attempts-threshold threshold :attempt-ttl-ms 60000))

(defn new-limits
  "The limits of this process: `:calls`, a throttle of 60 calls per user, as each can hold a request thread for up to
  its timeout."
  []
  {:calls (per-user 60)})

(def ^:private limits
  (system/mutable-component-handle ::limits new-limits))

(defn- charge!
  "Count a call against the current user's throttle `tier`, `:calls`, and throw a 429 once it is spent, with the message
  `message-fn` makes of the seconds to wait."
  [tier message-fn]
  (try
    (check-per-key (tier @limits) api/*current-user-id*)
    (catch ExceptionInfo e
      (let [seconds (u.throttle/retry-after-seconds e)]
        (throw (http-request/error 429 "too-many-requests" (message-fn seconds) :retry-after seconds))))))

(defn check-call!
  "Count a call of an HTTP action against the current user's calls a minute."
  []
  (charge! :calls #(tru "You made more than 60 calls of HTTP actions in a minute. Try again in {0} seconds." %)))
