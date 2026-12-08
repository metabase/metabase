(ns metabase-enterprise.security-center.health-check.util
  "What the Security Center health checks share: the items a check returns, and the stored results of the background
  checks."
  (:require
   [java-time.api :as t]
   [metabase-enterprise.security-center.settings :as settings]
   [metabase.config.core :as config]
   [metabase.security-center.schema :as security-center.schema]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

;;; Items

(mr/def ::items
  "What the `:run` of a check returns: at least one item, so a check always reports something."
  [:sequential {:min 1} ::security-center.schema/health-check-item])

(defn item
  "A health check item with `status` and `message`."
  [status message]
  {:status status, :message (str message)})

(defn pass-or-fail
  "A passing item with `pass-message` when `ok?`, else a failing one with `fail-message`."
  [ok? pass-message fail-message]
  (if ok?
    (item :pass pass-message)
    (item :fail fail-message)))

;;; Stored results of the background checks

(defn- stored
  [id]
  ;; another node may have stored a result after this process cached the setting
  (binding [config/*disable-setting-cache* true]
    (get (settings/security-center-health-check-results) id)))

(mu/defn stored-result :- [:maybe :map]
  "What the last refresh of the background check `id` returned, read back from JSON: a keyword that the refresh stored
  as a value comes back as a string."
  [id :- ::security-center.schema/health-check-id]
  (:result (stored id)))

(defn stored-checked-at
  "When the last refresh of the background check `id` stored its result, or nil when none has."
  [id]
  (some-> (stored id) :checked_at t/offset-date-time))

(defn store-result!
  "Stores `result` as what the refresh of the background check `id` returned just now."
  [id result]
  ;; Read, then write the whole map: two refreshes of different checks that store at the same moment can lose one
  ;; key. Acceptable while there is one background check; the next refresh stores it again.
  (settings/security-center-health-check-results!
   (assoc (settings/security-center-health-check-results) id {:result     result
                                                              :checked_at (t/offset-date-time)})))
