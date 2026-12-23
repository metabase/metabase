(ns metabase.oauth-server.last-use
  "When a registered client last acted as one of this instance's users: the throttled `last_used_at` write."
  (:require
   [metabase.global-system.system :as system]
   [metabase.oauth-server.models.oauth-client :as oauth-client]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.timer-cache :as timer-cache]))

(def ^:private client-last-used-times
  (system/mutable-component-handle ::client-last-used-times timer-cache/cache))

(def ^:private last-used-write-throttle-ms
  60000)

(mu/defn prune-client-use-cache! :- :nil
  "Drop the throttle entries older than the window."
  []
  (timer-cache/prune! @client-last-used-times last-used-write-throttle-ms))

(mu/defn clear-client-use-cache! :- :nil
  "Empty the throttle cache. Intended for use in tests."
  []
  (timer-cache/clear! @client-last-used-times))

(mu/defn set-client-last-used-at-if-due! :- :nil
  "Stamp `last_used_at` on `client-id` unless a write for it is throttled. Never throws."
  [client-id :- :string]
  (when (timer-cache/record-if-due! @client-last-used-times last-used-write-throttle-ms client-id)
    (try
      (oauth-client/set-oauth-client-last-used-at! client-id)
      (catch Exception e
        (log/warnf "Failed to update OAuth client last_used_at: %s" (ex-message e)))))
  nil)
