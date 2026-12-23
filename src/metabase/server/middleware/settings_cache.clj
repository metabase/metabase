(ns metabase.server.middleware.settings-cache
  "Ring middleware to check for settings updates based on a cookie value."
  (:require
   [metabase.settings.core :as setting]
   [metabase.util.log :as log]
   [ring.util.response :as response]))

(def ^:private settings-last-updated-cookie-name "metabase.SETTINGS_LAST_UPDATED")

(def ^:private cookie-options
  {:path      "/"
   :max-age   (* 5 60)
   :same-site :lax})

(defn- check-settings-cache-if-cookie-differs!
  "If the request's cookie holds a marker other than the cached `settings-last-updated` marker, check whether the
  settings cache is stale and reload it if so. Return the check result, or nil if the cookie did not prompt a check."
  [request]
  (when-let [cookie-marker (get-in request [:cookies settings-last-updated-cookie-name :value])]
    (when (not= cookie-marker (setting/cached-marker))
      (log/info "Settings cookie differs from the cached settings marker. Checking whether the cache is stale...")
      (setting/force-restore-cache!))))

(defn- maybe-set-settings-last-updated-cookie
  [cookie-checked? unchecked-marker response]
  (if (or cookie-checked?
          (-> response :mb/cookies :cookie/settings-cache-timestamp))
    (let [marker (do
                   ;; A setting written in a transaction leaves a check due after the commit.
                   (when-not cookie-checked?
                     (setting/restore-cache-if-needed!))
                   (setting/cached-marker))]
      (cond
        ;; When a check was skipped, do not send the same unverified marker back after a write.
        (and marker (not= marker unchecked-marker))
        (response/set-cookie (update response :mb/cookies dissoc :cookie/settings-cache-timestamp)
                             settings-last-updated-cookie-name
                             marker
                             cookie-options)

        (and cookie-checked? (nil? marker))
        (response/set-cookie response settings-last-updated-cookie-name "" (assoc cookie-options :max-age 0))

        :else response))
    response))

(defn wrap-settings-cache-check
  "Middleware that forces a check of the settings cache when the request's settings cookie differs from the cached
  `settings-last-updated` marker. Update the cookie after a completed check or when the request changes the marker."
  [handler]
  ;; The cookie carries the marker of a setting change from the instance that made it to the instance that serves the
  ;; user's next request, so that instance sees the change without waiting for the periodic check.
  (fn [request respond raise]
    (let [check-result     (check-settings-cache-if-cookie-differs! request)
          cookie-checked?  (contains? #{:unchanged :reloaded} check-result)
          unchecked-marker (when (= :not-checked check-result) (setting/cached-marker))]
      (handler request
               (comp respond #(maybe-set-settings-last-updated-cookie cookie-checked? unchecked-marker %))
               raise))))
