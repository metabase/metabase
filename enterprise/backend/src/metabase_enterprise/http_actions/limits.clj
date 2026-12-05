(ns metabase-enterprise.http-actions.limits
  "What keeps a user, and the services HTTP actions call, from being flooded: a throttle on every call. Its refusal is a
  429 `too-many-requests`, whose `:retry-after` the endpoint answers as a `Retry-After` header."
  (:require
   [metabase.api.common :as api]
   [metabase.global-system.system :as system]
   [metabase.util.throttle :as u.throttle]
   [throttle.core :as throttle])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- per-user
  "A throttle of at most `threshold` calls per user in any minute."
  [threshold]
  (throttle/make-throttler :user-id :attempts-threshold threshold :attempt-ttl-ms 60000))

(defn new-limits
  "The limits of this process: `:calls`, a throttle of 60 calls per user, as each can hold a request thread for up to
  its timeout."
  []
  {:calls (per-user 60)})

(def ^:private limits
  "The [[new-limits]] of this process."
  (system/mutable-component-handle ::limits new-limits))

(defn limits-handle
  "The [[metabase.global-system.mutable-component/MutableComponentHandle]] for the limits of calls of HTTP actions, a
  [[new-limits]]."
  []
  limits)

(defn- too-many-requests
  "A 429 `too-many-requests` with `message`, saying to retry in `retry-after` seconds, for a call refused before it
  reached the upstream."
  [message retry-after]
  (ex-info message {:status-code 429
                    :error-code  "too-many-requests"
                    :retry-after retry-after}))

(defn- charge!
  "Count a call against the current user's throttle `tier`, `:calls`, and throw a 429 with `:retry-after` once it is
  spent."
  [tier]
  (try
    (throttle/check (tier @limits) api/*current-user-id*)
    (catch ExceptionInfo e
      (throw (too-many-requests (ex-message e) (u.throttle/retry-after-seconds e))))))

(defn check-call!
  "Count a call of an HTTP action against the current user's calls a minute."
  []
  (charge! :calls))
