(ns metabase.channel.form-input
  "The channel form-input data: which channel types exist and which are configured, with the Slack choices."
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.channel.db :as channel.db]
   [metabase.channel.settings :as channel.settings]
   [metabase.channel.slack :as channel.slack]
   [metabase.permissions.core :as perms]))

(set! *warn-on-reflection* true)

(def channel-types
  "Map which contains the definitions for each type of pulse channel we allow.  Each key is a channel type with a map
   which contains any other relevant information for defining the channel.  E.g.

   {:email {:name \"Email\", :recipients? true}
    :slack {:name \"Slack\", :recipients? false}}"
  {:email {:type              "email"
           :name              "Email"
           :allows_recipients true
           :recipients        ["user" "email"]
           :schedules         [:hourly :daily :weekly :monthly]}
   :slack {:type              "slack"
           :name              "Slack"
           :allows_recipients false
           :schedules         [:hourly :daily :weekly :monthly]
           :fields            [{:name        "channel"
                                :type        "select"
                                :displayName "Post to"
                                :options     []
                                :required    true}]}
   :http  {:type              "http"
           :name              "Webhook"
           :allows_recipients false
           :schedules         [:hourly :daily :weekly :monthly]}})

(defn slack-restricted-user?
  "Whether the current user may not send to Slack: a sandboxed, impersonated or tenant user."
  []
  (or (perms/sandboxed-or-impersonated-user?)
      (some? (:tenant_id @api/*current-user*))))

(defn form-input
  "The channel types with whether each is configured, as `{:channels {...}}`. Slack is left out for
  [[slack-restricted-user?]]s, and carries the cached channels and users as options otherwise."
  []
  (let [chan-types (-> channel-types
                       (assoc-in [:slack :configured] (channel.settings/slack-configured?))
                       (assoc-in [:email :configured] (channel.settings/email-configured?))
                       (assoc-in [:http :configured] (channel.db/active-http-channel-exists?)))]
    {:channels (cond
                 (slack-restricted-user?)
                 (dissoc chan-types :slack)

                 ;; no Slack integration, so we are g2g
                 (not (get-in chan-types [:slack :configured]))
                 chan-types

                 ;; if we have Slack enabled return cached channels and users
                 :else
                 (try
                   (future (channel.slack/refresh-channels-and-usernames-when-needed!))
                   (assoc-in chan-types
                             [:slack :fields 0 :options]
                             (->> (channel.settings/slack-cached-channels-and-usernames)
                                  :channels
                                  (m/distinct-by :id)
                                  (m/distinct-by :display-name)
                                  (mapv (fn [{:keys [display-name id]}]
                                          {:displayName display-name :id id}))))
                   (catch Throwable e
                     (assoc-in chan-types [:slack :error] (.getMessage e)))))}))
