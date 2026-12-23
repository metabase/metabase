(ns metabase-enterprise.http-actions.limits
  "What keeps a user from flooding this instance with calls of HTTP actions: a throttle on every call. Its refusal is a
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

(defn- per-user
  "A function of a user id that counts a call of that user and throws a `throttle.core` error once they made more than
  `threshold` calls in any minute. Each user gets a throttler of their own, since one throttler keeps every key's
  attempts in one list that each check walks; it is dropped once unchecked for two minutes, when it holds no attempt."
  [threshold]
  (let [^Cache throttlers       (.. (CacheBuilder/newBuilder)
                                    (expireAfterAccess (Duration/ofMinutes 2))
                                    (build))
        ^Callable new-throttler #(throttle/make-throttler :user-id :attempts-threshold threshold :attempt-ttl-ms 60000)]
    (fn [user-id]
      (throttle/check (.get throttlers user-id new-throttler) user-id))))

(defn new-limits
  "The limits of this process: a throttle of 60 calls per user, as each can hold a request thread for up to its
  timeout."
  []
  (per-user 60))

(def ^:private limits
  (system/mutable-component-handle ::limits new-limits))

(defn check-call!
  "Count a call of an HTTP action against the current user's calls a minute, and throw a 429 once they are spent."
  []
  (try
    (@limits api/*current-user-id*)
    (catch ExceptionInfo e
      (let [seconds (u.throttle/retry-after-seconds e)]
        (throw (http-request/error
                429 "too-many-requests"
                (tru "You made more than 60 calls of HTTP actions in a minute. Try again in {0} seconds." seconds)
                :retry-after seconds))))))
