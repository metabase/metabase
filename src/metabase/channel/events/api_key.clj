(ns metabase.channel.events.api-key
  "Email instance admins when a key managed on the API keys page is created or regenerated."
  (:require
   [java-time.api :as t]
   [metabase.api.common :as api]
   [metabase.app-db.core :as mdb]
   [metabase.channel.db :as channel.db]
   [metabase.channel.settings :as channel.settings]
   [metabase.events.core :as events]
   [metabase.notification.core :as notification]
   [metabase.request.current :as request]
   [metabase.util.date-2 :as u.date]
   [metabase.util.events :as u.events]
   [metabase.util.i18n :refer [trs]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(events/derive! :event/api-key-create ::generated)
(events/derive! :event/api-key-update ::generated)

(mu/defn- actor :- :string
  []
  (let [{user-type :type key-name :first_name :keys [email]} @api/*current-user*]
    (case user-type
      :personal email
      :api-key  (trs "API key “{0}”" key-name)
      (trs "Automated setup"))))

(mu/defn- email-handler :- :map
  [admins :- [:sequential :map]]
  {:channel_type :channel/email
   :recipients   (mapv (fn [admin]
                         {:type :notification-recipient/user :user_id (:id admin) :user admin})
                       admins)
   :template     {:channel_type :channel/email
                  :details      {:type           "email/handlebars-resource"
                                 :path           "api_key_generated"
                                 :subject        "[{{context.site_name}}] API key {{payload.event_info.action}}"
                                 :recipient-type "bcc"}}})

(mu/defn- notify-admins! :- :nil
  [topic :- :keyword, api-keys :- [:sequential :map], admins :- [:sequential :map]]
  (let [handler (email-handler admins)
        info    {:action     (if (= topic :event/api-key-create) "created" "regenerated")
                 :actor      (actor)
                 :ip-address (some-> (request/current-request) request/ip-address)
                 :timestamp  (u.date/format "yyyy-MM-dd HH:mm:ss 'UTC'" (t/instant))}]
    (doseq [{key-name :name group :group} (t2/hydrate api-keys :group)]
      ;; Only queue the fields shown in the email. The event also contains credential material.
      (let [payload {:event_topic :event/api-key-generated
                     :event_info  (assoc info :key-name key-name :group-name (:name group))}]
        (mdb/do-after-commit
         #(notification/send-notification! {:payload_type :notification/system-event
                                            :payload      payload
                                            :handlers     [handler]}))))))

(methodical/defmethod events/publish-event! ::generated
  [topic {:keys [changes]}]
  (try
    (let [api-keys (into []
                         (comp (filter #(u.events/changed? % :key_prefix))
                               (map :object)
                               (remove #(= :scim (:scope %))))
                         changes)]
      (when (and (seq api-keys) (channel.settings/email-configured?))
        (when-let [admins (not-empty (channel.db/accepted-admins))]
          (notify-admins! topic api-keys admins))))
    (catch Exception e
      (log/errorf "Could not prepare notification for %s (%s)" topic (class e)))))
