(ns metabase-enterprise.http-actions.limits
  "What keeps a user, and the services HTTP actions call, from being flooded: a throttle on every call, one on the calls
  that reach the upstream, and the actions held back because their upstream asked to wait. Each refusal is the same 429
  `too-many-requests`, whose `:retry-after` the endpoint answers as a `Retry-After` header."
  (:require
   [metabase-enterprise.http-actions.cache :as http-cache]
   [metabase.api.common :as api]
   [metabase.global-system.mutable-component :as mc]
   [metabase.global-system.system :as system]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.throttle :as u.throttle])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(defn- per-user
  "A throttle of at most `threshold` calls per user in any minute."
  [threshold]
  (u.throttle/make-per-key-throttler :user-id :attempts-threshold threshold :attempt-ttl-ms 60000))

(defn new-limits
  "The limits of this process: `:calls`, a throttle of 120 calls per user, those answered from a stored entry included,
  as each reads the app DB and the others can hold a request thread for up to their timeout; `:upstream`, one of 60
  calls per user that the upstream answers; and `:holds`, the [[http-cache/now-nanos]] at which the hold of each
  HTTP action held back, by id, ends."
  []
  {:calls    (per-user 120)
   :upstream (per-user 60)
   :holds    {}})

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
  reached the upstream, which records no audit row."
  [message retry-after]
  (ex-info message {:status-code                         429
                    :error-code                          "too-many-requests"
                    :retry-after                         retry-after
                    :metabase.actions.audit/unrecorded? true}))

(defn- charge!
  "Count a call against the current user's throttle `tier`, `:calls` or `:upstream`, and throw a 429 with `:retry-after`
  once it is spent, with the message `message-fn` makes of the seconds to wait."
  [tier message-fn]
  (try
    (u.throttle/check-per-key (tier @limits) api/*current-user-id*)
    (catch ExceptionInfo e
      (let [seconds (u.throttle/retry-after-seconds e)]
        (throw (too-many-requests (message-fn seconds) seconds))))))

(defn check-call!
  "Count a call of an HTTP action, whatever answers it, against the current user's calls a minute."
  []
  (charge! :calls #(tru "You made more than 120 calls of HTTP actions in a minute. Try again in {0} seconds." %)))

(defn charge-upstream!
  "Count a call that the upstream answers, one not answered from a stored entry, against the current user's upstream
  calls a minute."
  []
  (charge! :upstream
           #(tru "You made more than 60 calls in a minute that reach the services HTTP actions call. Try again in {0} seconds." %)))

(defn check-hold!
  "Throw a 429 with the seconds left as `:retry-after` while the HTTP action with `action-id` is held back because its
  upstream asked to wait."
  [action-id]
  (when-let [ends (get-in @limits [:holds action-id])]
    (let [left (- ends (http-cache/now-nanos))]
      (when (pos? left)
        (let [seconds (long (Math/ceil (/ left 1e9)))]
          (throw (too-many-requests
                  (tru "The service this action calls asked to wait. Try again in {0} seconds." seconds)
                  seconds)))))))

(defn hold!
  "Hold the HTTP action with `action-id` back for `seconds`, as its upstream asked, and forget the holds that ended."
  [action-id seconds]
  (when (pos? seconds)
    (mc/swap! limits update :holds
              (fn [holds]
                (let [now (http-cache/now-nanos)]
                  (-> (into {} (filter (fn [[_ ends]] (< now ends))) holds)
                      (assoc action-id (+ now (* seconds 1000000000)))))))))
