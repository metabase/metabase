(ns metabase.pulse.send
  "Code related to sending Pulses (Alerts or Dashboard Subscriptions)."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase.models.interface :as mi]
   [metabase.notification.core :as notification]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.task-history.core :as task-history]
   [metabase.util :as u]
   [metabase.util.cron :as u.cron]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Creating Notifications To Send                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- alert-or-pulse [pulse]
  (if (:dashboard_id pulse)
    :pulse
    :alert))

(defn- channel-recipients
  [pulse-channel]
  (case (keyword (:channel_type pulse-channel))
    :slack
    [{:type    :notification-recipient/raw-value
      :details (let [details    {:value (get-in pulse-channel [:details :channel])}
                     channel-id (get-in pulse-channel [:details :channel_id])]
                 (if channel-id
                   (assoc details :channel_id channel-id)
                   details))}]
    :email
    (for [recipient (:recipients pulse-channel)]
      (if-not (:id recipient)
        {:type :notification-recipient/raw-value
         :details {:value (:email recipient)}}
        {:type    :notification-recipient/user
         :user_id (:id recipient)
         :user    recipient}))
    :http
    []
    (do
      (log/warnf "Unknown channel type %s" (:channel_type pulse-channel))
      [])))

(defn- pc->channel
  "The Channel row of an HTTP pulse channel, or nil for email and Slack pulse channels, which have none."
  [{channel-type :channel_type :as pulse-channel}]
  (when (= :http (keyword channel-type))
    (pulse.db/channel (:channel_id pulse-channel))))

(defn- get-notification-handler
  [pulse-channel]
  (let [channel      (pc->channel pulse-channel)
        channel-type (keyword "channel" (name (:channel_type pulse-channel)))]
    {:channel_type    channel-type
     :channel         channel
     :recipients      (channel-recipients pulse-channel)
     :attachment_only (boolean (get-in pulse-channel [:details :attachment_only]))
     :include_pdf     (boolean (get-in pulse-channel [:details :include_pdf]))}))

(defn- maybe-name [x] (some-> x name))

(defn- notification-info
  [pulse dashboard pulse-channel]
  (if (= :pulse (alert-or-pulse pulse))
    {:id                     (:id pulse)
     :payload_type           :notification/dashboard
     :creator_id             (:creator_id pulse)
     :dashboard_subscription {:id                               (:id pulse)
                              :dashboard_id                     (:id dashboard)
                              :parameters                       (:parameters pulse)
                              :skip_if_empty                    (:skip_if_empty pulse)
                              :disable_links                    (:disable_links pulse)
                              :dashboard_subscription_dashcards (map
                                                                 #(merge {:card_id (:id %)
                                                                          :dashboard_card_id (:dashboard_card_id %)}
                                                                         (select-keys % [:include_xls :include_csv :pivot_results :format_rows]))
                                                                 (:cards pulse))}
     ;; only a dashboard subscription email has a subject; an alert handler must not carry the key
     :handlers               [(m/assoc-some (get-notification-handler pulse-channel)
                                            :subject (get-in pulse-channel [:details :subject]))]}
    {:id            (:id pulse)
     :payload_type  :notification/card
     :creator_id    (:creator_id pulse)
     :payload       {:id             (:id pulse)
                     :card_id        (:id (-> pulse :cards first))
                     :send_once      (true? (:alert_first_only pulse))
                     :send_condition (cond
                                       (= "rows" (:alert_condition pulse)) :has_result
                                       (:alert_above_goal pulse)           :goal_above
                                       :else                               :goal_below)}

     :subscriptions [{:type :notification-subscription/cron
                      :cron_schedule (u.cron/schedule-map->cron-string (-> (select-keys pulse-channel u.cron/schedule-keys)
                                                                           (update :schedule_type maybe-name)
                                                                           (update :schedule_day maybe-name)
                                                                           (update :schedule_frame maybe-name)))}]
     :handlers      [(get-notification-handler pulse-channel)]}))

(defn- delivery-failure?
  "Whether `e`, thrown by [[notification/send-notification!]], is a delivery failure."
  [e]
  (= :notification/delivery-failed (:error-code (ex-data e))))

(defn- failed-channel-names
  "One line that names each failed channel once: the channel type, and the channel id when there is one."
  [failed-handlers]
  (str/join ", " (distinct (for [{:keys [channel_type channel_id]} failed-handlers]
                             (cond-> (u/qualified-name channel_type)
                               channel_id (str " " channel_id))))))

(defn- delivery-failure
  "One exception for the delivery failures of a pulse: the failed channels in the message, all their entries under
  `:failed-handlers`, `:error-code :notification/delivery-failed` and `:status-code 502`."
  [pulse delivery-failures]
  (let [failed-handlers (into [] (mapcat (comp :failed-handlers ex-data)) delivery-failures)]
    (ex-info (tru "Failed to deliver to {0}" (failed-channel-names failed-handlers))
             {:status-code     502
              :error-code      :notification/delivery-failed
              :notification-id (:id pulse)
              :failed-handlers failed-handlers
              :response/keys   #{:failed-handlers}})))

(defn- send-pulse!*
  [{:keys [channels channel-ids] :as pulse} dashboard async?]
  (let [;; `channel-ids` is the set of channels to send to now, so only send to those. Note the whole set of channels
        channels (if (seq channel-ids)
                   (filter #((set channel-ids) (:id %)) channels)
                   channels)]
    (let [delivery-failures (volatile! [])]
      (doseq [pulse-channel channels]
        (try
          ;; every channel has the pulse id as `:id`, so each one gets its own queue key: the notification queue would
          ;; otherwise replace a queued channel with the next one
          (notification/send-notification! (vary-meta (notification-info pulse dashboard pulse-channel)
                                                      assoc :notification/queue-key [(:id pulse) (:id pulse-channel)])
                                           :notification/sync? (not async?))
          (catch Exception e
            (log/errorf "[Pulse %d] Error sending to %s channel: %s" (:id pulse) (:channel_type pulse-channel) (ex-message e))
            (when (delivery-failure? e)
              (vswap! delivery-failures conj e)))))
      ;; A synchronous send is a test send from `POST /api/pulse/test`, and its caller must learn that a channel did not
      ;; deliver. The scheduled job sends asynchronously, so its failures are logged by the notification worker. Other
      ;; errors keep the old behaviour: logged, not raised.
      (when-let [failed (and (not async?) (seq @delivery-failures))]
        (throw (delivery-failure pulse failed))))
    nil))

(defn pulse->task-run-info
  "Extract task run info from a pulse for use with [[metabase.task-history.core/with-task-run]].
   - Dashboard subscriptions: entity_type :dashboard
   - Legacy pulses (no dashboard): entity_type :card (first card)
   - Returns nil if neither dashboard_id nor cards are present.
   The pulse id is the notification_id of the run, as in the run that [[metabase.notification.core/send-notification!]]
   opens for a test send, so that a reader can find the runs of one subscription."
  [{dashboard-id :dashboard_id, :keys [id cards]}]
  (cond
    dashboard-id
    {:run_type        :subscription
     :entity_type     :dashboard
     :entity_id       dashboard-id
     :notification_id id}

    (seq cards)
    {:run_type        :subscription
     :entity_type     :card
     :entity_id       (:id (first cards))
     :notification_id id}

    :else nil))

(defn send-pulse!
  "Execute and Send a `Pulse`, optionally specifying the specific `PulseChannels`.  This includes running each
   `PulseCard`, formatting the content, and sending the content to any specified destination.

  `channel-ids` is the set of channel IDs to send to *now* -- this may be a subset of the full set of channels for
  the Pulse.

   Example:

    (send-pulse! pulse)                    ; Send to all Channels
    (send-pulse! pulse :channel-ids [312]) ; Send only to Channel with :id = 312"
  [{:keys [dashboard_id], :as pulse} & {:keys [channel-ids async?]
                                        :or   {async? false}}]
  {:pre [(map? pulse) (integer? (:creator_id pulse))]}
  ;; with-task-run is a no-op if already nested (e.g., from scheduler)
  (task-history/with-task-run (some-> (pulse->task-run-info pulse)
                                      (assoc :auto-complete (not async?)))
    (let [dashboard (pulse.db/dashboard dashboard_id)
          pulse     (-> (mi/instance :model/Pulse pulse)
                        ;; This is usually already done by this step, in the `send-pulses` task which uses `retrieve-pulse`
                        ;; to fetch the Pulse.
                        models.pulse/hydrate-notification
                        (merge (when channel-ids {:channel-ids channel-ids})))]
      (when (not (:archived dashboard))
        (send-pulse!* pulse dashboard async?)))))
