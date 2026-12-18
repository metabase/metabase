(ns metabase.metabot.tools.subscriptions
  "Create dashboard subscriptions for the Chat and Slack profiles.

  The Chat profile's variant subscribes a Slack channel that the model names."
  (:require
   [metabase.api.common :as api]
   [metabase.appearance.core :as appearance]
   [metabase.channel.settings :as channel.settings]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.create-alert :as tools.create-alert]
   [metabase.metabot.tools.shared :as shared]
   [metabase.models.interface :as mi]
   [metabase.notification.api :as notification.api]
   [metabase.util.i18n :refer [tru]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- create-notification!
  "Create the dashboard notification that sends `dashcards` of `dashboard` to the cached Slack `channel` on `schedule`, and
  return it. It stores no filter values, so the dashboard's own filters apply at send."
  [{dashboard-id :id} dashcards channel schedule]
  (tools.create-alert/do-with-refusal
   ::no-subscription-permission
   (tru "You don''t have permission to create a subscription for this dashboard.")
   #(notification.api/create-notification!
     {:payload_type  :notification/dashboard
      :active        true
      :creator_id    api/*current-user-id*
      :payload       {:dashboard_id                     dashboard-id
                      :parameters                       []
                      :skip_if_empty                    false
                      :dashboard_subscription_dashcards (notification.api/dashboard-subscription-dashcards dashcards)}
      :subscriptions [{:type          :notification-subscription/cron
                       :cron_schedule (tools.create-alert/schedule->cron schedule)}]
      :handlers      [{:channel_type :channel/slack
                       :recipients   [(tools.create-alert/slack-recipient channel)]}]})))

(defn- dashboard-for-subscription [dashboard-id]
  (let [dashboard (tools/with-entity {:kind :dashboard :id dashboard-id}
                    (-> (metabot.db/dashboard dashboard-id)
                        api/read-check
                        (t2/hydrate [:dashcards :card])))
        _         (when (shared/curated-only?)
                    (curation/check-curated-subject! (str "dashboard " dashboard-id) ["dashboard" dashboard-id]))
        dashcards (filter (comp int? :id :card) (:dashcards dashboard))]
    (when-not (every? mi/can-read? (t2/hydrate (map :card dashcards) :can_read))
      (tools/unrecoverable!
       ::dashboard-cards-not-readable
       {:user-message (tru "You can''t subscribe to this dashboard, because you don''t have access to every question on it.")
        :data         {:dashboard-id dashboard-id}}))
    (assoc dashboard :dashcards dashcards)))

(defn- subscribe-to-dashboard! [{dashboard-id :id :as dashboard} channel schedule]
  (let [notification (create-notification! dashboard (:dashcards dashboard) channel schedule)]
    {:output (str "Created subscription " (:id notification) " to dashboard \"" (:name dashboard) "\" (ID " dashboard-id
                  "), posting to " (:display-name channel) ".")}))

(defn create-dashboard-subscription!
  "Subscribe Slack `channel` to dashboard `dashboard-id` and return the tool result.

  `channel` is an entry, `{:display-name :id}`, of Metabase's cached list of Slack channels. Delivery follows `schedule`.
  Throws the declared not-found error when the dashboard is missing or unreadable, and an
  unrecoverable error when the user can read it but may not subscribe to it."
  [{:keys [dashboard-id channel schedule]}]
  (subscribe-to-dashboard! (dashboard-for-subscription dashboard-id) channel schedule))

(tools/defrecoverable unknown-slack-channel!
  "`slack_channel` names no channel or user in Metabase's cached list of Slack channels and users."
  {:payload [:map {:closed true} [:slack-channel :string]]}
  [{:keys [slack-channel]}]
  {:message  (str (appearance/application-name) " can't find a Slack channel or user named " (pr-str slack-channel) "."
                  " It can send to public channels, private channels that the " (appearance/application-name) " app"
                  " has been added to, and users. A channel created in the last few hours may not be available yet.")
   :recovery [{:uses #{}
               :text "Ask the user for the channel's exact name, as it appears in Slack."}]})

(def ^:private tool-description
  (str "Send a dashboard to a Slack channel on a schedule. Slack must be connected in Metabase settings. "
       "This tool cannot send email: say so if the user asks for it."))

(defrecord CreateDashboardSubscriptionTool []
  tools/Tool
  (declaration [_]
    {:name            "create_dashboard_subscription"
     :description     tool-description
     :scope           scope/agent-dashboard-subscribe
     :args            [:map {:closed true}
                       [:dashboard_id :int]
                       [:slack_channel [:string {:min 1}]]
                       [:schedule tools.create-alert/schedule-schema]]
     :metabot/writes? true})

  (handle [_ {:keys [dashboard_id slack_channel schedule]} _ctx]
    (tools.create-alert/check-slack-configured!)
    (let [dashboard (dashboard-for-subscription dashboard_id)
          entry     (channel.settings/find-cached-slack-channel-or-username slack_channel)
          channel   (if (:display-name entry)
                      entry
                      (unknown-slack-channel! {:slack-channel slack_channel}))]
      (subscribe-to-dashboard! dashboard channel schedule))))

(def create-dashboard-subscription-tool
  "`create_dashboard_subscription` for the Chat profile."
  (->CreateDashboardSubscriptionTool))
