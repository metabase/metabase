(ns metabase-enterprise.http-actions.limits
  "What keeps a user, and the services HTTP actions call, from being flooded: a throttle on every call, one on the calls
  that reach the upstream, and the actions held back because their upstream asked to wait. Each refusal is the same 429
  `too-many-requests`, whose `:retry-after` the endpoint answers as a `Retry-After` header."
  (:require
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase-enterprise.http-request.core :as http-request]
   [metabase.api.common :as api]
   [metabase.global-system.mutable-component :as mc]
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
  "The limits of this process: per user, 120 `:calls` a minute, hits included, as each reads the app DB, and 60
  `:upstream` calls; and `:holds`, the [[http-cache/now-nanos]] at which each held back action's hold ends, by entity
  id."
  []
  {:calls    (per-user 120)
   :upstream (per-user 60)
   :holds    {}})

(def ^:private limits
  (system/mutable-component-handle ::limits new-limits))

(defn- too-many-requests
  "A 429 for a call refused before it reached the upstream, which records no audit row."
  [message retry-after]
  (http-request/error 429 "too-many-requests" message
                      :retry-after retry-after
                      :metabase.actions.audit/unrecorded? true))

(defn- charge!
  "Count a call against the current user's throttle `tier`, `:calls` or `:upstream`, and throw a 429 once it is spent,
  with the message `message-fn` makes of the seconds to wait."
  [tier message-fn]
  (try
    (check-per-key (tier @limits) api/*current-user-id*)
    (catch ExceptionInfo e
      (let [seconds (u.throttle/retry-after-seconds e)]
        (throw (too-many-requests (message-fn seconds) seconds))))))

(defn check-call!
  "Count a call of an HTTP action, whatever answers it, against the current user's calls a minute."
  []
  (charge! :calls #(tru "You made more than 120 calls of HTTP actions in a minute. Try again in {0} seconds." %)))

(defn charge-upstream!
  "Count a call that the upstream answers against the current user's upstream calls a minute."
  []
  (charge! :upstream
           #(tru "You made more than 60 calls in a minute that reach the services HTTP actions call. Try again in {0} seconds." %)))

(defn check-hold!
  "Throw a 429 with the seconds left while the HTTP action with the entity id `action-eid` is held back."
  [action-eid]
  (when-let [ends (get-in @limits [:holds action-eid])]
    (let [left (- ends (http-cache/now-nanos))]
      (when (pos? left)
        (let [seconds (long (Math/ceil (/ left 1e9)))]
          (throw (too-many-requests
                  (tru "The service this action calls asked to wait. Try again in {0} seconds." seconds)
                  seconds)))))))

(defn hold!
  "Hold the HTTP action with the entity id `action-eid` back for `seconds`, as its upstream asked."
  [action-eid seconds]
  (mc/swap! limits assoc-in [:holds action-eid] (+ (http-cache/now-nanos) (* seconds 1000000000))))
