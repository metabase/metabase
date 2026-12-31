(ns metabase.login-history.models.login-history
  (:require
   [java-time.api :as t]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.login-history.app-db-copy :as login-history.app-db-copy]
   [metabase.login-history.db :as login-history.db]
   [metabase.login-history.schema :as login-history.schema]
   [metabase.login-history.settings :as login-history.settings]
   [metabase.request.core :as request]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :as i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.realize :as t2.realize]))

(set! *warn-on-reflection* true)

(defn- timezone-display-name [^java.time.ZoneId zone-id]
  (when zone-id
    (.getDisplayName zone-id
                     java.time.format.TextStyle/SHORT_STANDALONE
                     (i18n/user-locale))))

(defn human-friendly-infos
  "Return human-friendly versions of the info in one or more LoginHistory instances. Powers the login history API
  endpoint and login on new device email.

  This can potentially take a few seconds to complete, if the request to geocode the API request hangs for one reason
  or another -- keep that in mind when using this."
  [history-items]
  (let [ip-addresses (map :ip_address history-items)
        ip->info     (request/geocode-ip-addresses ip-addresses)]
    (for [history-item history-items
          :let         [{location-description :description, timezone :timezone} (get ip->info (:ip_address history-item))]]
      (-> history-item
          (assoc :location location-description
                 :timezone (timezone-display-name timezone))
          (update :timestamp (fn [timestamp]
                               (if (and timestamp timezone)
                                 (t/zoned-date-time (u.date/with-time-zone-same-instant timestamp timezone) timezone)
                                 timestamp)))
          (update :device_description request/describe-user-agent)))))

(methodical/defmethod t2/table-name :model/LoginHistory [_model] :login_history)

(doto :model/LoginHistory
  (derive :metabase/model))

(t2/define-after-select :model/LoginHistory
  [{active :active, :as login-history}]
  ;; session ID is sensitive, so it's better if we don't even return it. What callers get instead is `active`, which
  ;; `login-history.db/login-history-for-user` computes in SQL as 1/0: whether the session the login created is
  ;; still live.
  (cond-> (t2.realize/realize login-history)
    (some? active) (assoc :active (= 1 (long active)))
    true           (dissoc :session_id)))

(defn first-login-ever?
  "Return true if this is the first login ever for the given user-id."
  [{user-id :user_id}]
  (some-> (login-history.db/login-history-ids-for-user user-id 2)
          count
          (= 1)))

(defn first-login-on-this-device?
  "Return true if this is the first login for the given user-id on the device"
  [{user-id :user_id, device-id :device_id}]
  (some-> (login-history.db/login-history-ids-for-user-device user-id device-id 2)
          count
          (= 1)))

(def ^:private new-device-email-rate-limit-window-hours 24)

(defn too-many-new-device-emails-recently?
  "Per-user circuit breaker — true if this user has already triggered
   `new-device-email-rate-limit-cap` first-time `(user_id, device_id)` events in the last
   window. Over-counts first-login-ever rows (those never email) — safe direction for a
   breaker."
  [user-id]
  (> (login-history.db/first-device-login-count-since user-id new-device-email-rate-limit-window-hours)
     (login-history.settings/new-device-email-rate-limit-cap)))

(t2/define-before-update :model/LoginHistory [_login-history]
  (throw (RuntimeException. (tru "You can''t update a LoginHistory after it has been created."))))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn create-login-history! :- ::login-history.schema/login-history.create
  "Insert the LoginHistory `row` of a login and return `row`."
  [row :- ::login-history.schema/login-history.create]
  (login-history.db/insert-login-history! row)
  row)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/LoginHistory [_model]
  {:skip?     false
   :transform login-history.app-db-copy/transform-login-history})

(defmethod serialization.spec/spec :model/LoginHistory [_model]
  nil)
