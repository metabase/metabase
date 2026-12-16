(ns metabase-enterprise.security-center.settings
  "Settings for Security Center notification channels."
  (:require
   [metabase-enterprise.security-center.db :as security-center.db]
   [metabase.permissions.core :as perms]
   [metabase.settings.core :as setting :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru]]))

(defn- remove-inactive-users
  "`recipients` without the user recipients whose User is not active."
  [recipients]
  (let [user-recipient? #(= :notification-recipient/user (:type %))
        active-ids      (security-center.db/active-user-ids
                         (into #{} (comp (filter user-recipient?) (keep :user_id)) recipients))]
    (filterv #(or (not (user-recipient? %)) (contains? active-ids (:user_id %))) recipients)))

(defsetting security-center-email-recipients
  (deferred-tru "List of email recipients for Security Center notifications.")
  :type       :json
  :default    nil
  :encryption :when-encryption-key-set
  :feature    :admin-security-center
  :visibility :admin
  :export?    false
  :doc        false
  :audit      :getter
  :getter     (fn []
                (or
                 (some->> (setting/get-value-of-type :json :security-center-email-recipients)
                          (mapv #(update % :type keyword))
                          not-empty
                          remove-inactive-users)
                 ;; default to all admins -- can't use (perms/admin-group) inline in :default as the group may not exist yet
                 [{:type :notification-recipient/group, :permissions_group_id (:id (perms/admin-group))}]))
  :setter     (fn [new-value]
                (when (empty? new-value)
                  (throw (ex-info (str (deferred-tru "At least one email recipient is required."))
                                  {:status-code 400})))
                (setting/set-value-of-type! :json :security-center-email-recipients new-value)))

(defsetting security-center-slack-channel
  (deferred-tru "Slack channel for Security Center notifications. Null means Slack notifications are disabled.")
  :type       :string
  :default    nil
  :encryption :when-encryption-key-set
  :feature    :admin-security-center
  :visibility :admin
  :export?    false
  :doc        false
  :audit      :getter
  :setter     (fn [new-value]
                (when (and (some? new-value)
                           (not (setting/get-value-of-type :boolean :slack-token-valid?)))
                  (throw (ex-info (str (deferred-tru "Slack is not configured for this instance."))
                                  {:status-code 400})))
                (setting/set-value-of-type! :string :security-center-slack-channel new-value)))

(def ^:private default-severity-repeat-days
  {:critical 1 :high 3 :medium 7 :low 7})

(defsetting security-center-severity-repeat-days
  "Number of days between repeat notifications for each severity level."
  :type       :json
  :default    default-severity-repeat-days
  :encryption :no
  :feature    :admin-security-center
  :visibility :internal
  :export?    false
  :doc        false
  :audit      :never
  :getter     (fn []
                (some-> (setting/get-value-of-type :json :security-center-severity-repeat-days)
                        (update-keys keyword))))

(defsetting security-center-last-synced-at
  "Timestamp of the last successful Security Center advisory sync."
  :type               :timestamp
  :default            nil
  :encryption         :no
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defsetting security-center-last-sync-attempted-at
  "Timestamp of the last Security Center advisory sync attempt, successful or not."
  :type               :timestamp
  :default            nil
  :encryption         :no
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defsetting security-center-last-sync-error
  "Error message of the last Security Center advisory sync, or nil if it succeeded."
  :type               :string
  :default            nil
  :encryption         :no
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defsetting security-center-last-evaluated-version
  "Version tag of the Metabase that last evaluated the advisories. When the running version differs, the advisory
  statuses were computed for another version and are evaluated again at startup."
  :type               :string
  :default            nil
  :encryption         :no
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defsetting security-center-fetched-engine-version
  "Matching-engine version of the last complete advisory sync. While it differs from the running engine's, a sync
  fetches every advisory, so each stores the matching query this engine runs."
  :type               :integer
  :default            nil
  :encryption         :no
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defsetting security-center-health-check-results
  "The last result of each background health check, keyed by check id: what its refresh returned, and when."
  :type               :json
  :default            nil
  :encryption         :when-encryption-key-set
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defsetting security-center-health-check-refresh-started-at
  "When the running refresh of the background health checks started, on any node; nil while none runs."
  :type               :timestamp
  :default            nil
  :encryption         :no
  :feature            :admin-security-center
  :visibility         :internal
  :export?            false
  :doc                false
  :audit              :never
  :include-in-list?   false
  :can-read-from-env? false)

(defn repeat-days-for-severity
  "Return repeat days for severity, defaults to 1 if not configured"
  [severity]
  (get (security-center-severity-repeat-days) severity 1))
