(ns metabase.pulse.task.send-pulses
  "Tasks related to running `Pulses`.

  `SendPulse` job will send a pulse to all channels that are scheduled to run at the same time.
  For example if you have an Alert that has scheduled to send to both slack and emails at 6am, this job will be triggered
  and send the pulse to both channels. "
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojurewerkz.quartzite.conversion :as qc]
   [clojurewerkz.quartzite.jobs :as jobs]
   [clojurewerkz.quartzite.triggers :as triggers]
   [metabase.channel.email.messages :as messages]
   [metabase.channel.settings :as channel.settings]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.models.pulse :as models.pulse]
   [metabase.pulse.send :as pulse.send]
   [metabase.pulse.task.send-pulses-trigger :as task.send-pulses-trigger]
   [metabase.pulse.write :as pulse.write]
   [metabase.request.core :as request]
   [metabase.task-history.core :as task-history]
   [metabase.task.core :as task]
   [metabase.tracing.core :as tracing]
   [metabase.util.log :as log])
  (:import
   (org.quartz JobExecutionContext)))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ Job: SendPulse ----------------------------------------------------

(defn- creator-cannot-read-dashboard?
  "Whether `pulse` has a dashboard that its creator, an active user, cannot read."
  [{:keys [creator_id dashboard_id]}]
  (boolean
   (and dashboard_id
        (pulse.db/user-active? creator_id)
        (request/with-current-user creator_id
          (not (pulse.write/may-read-dashboard? (pulse.db/dashboard dashboard_id)))))))

(defn- send-pulse!
  "Send the pulse `pulse-id` to its channels `channel-ids`. When its creator is an active user who cannot read its
  dashboard, nothing of the dashboard is sent, and the creator is emailed: one who can archive the pulse by unsubscribing,
  that they cannot read the dashboard, and any other, that the pulse is not sent. The second email is left out when
  email is not configured, because the pulse may go to Slack alone. The access of a deactivated creator is not checked,
  so the pulse is sent."
  [pulse-id channel-ids]
  (tracing/with-span :tasks "task.pulse.send" {:pulse/id            pulse-id
                                               :pulse/channel-count (count channel-ids)}
    (try
      (if-let [pulse (models.pulse/retrieve-notification pulse-id
                                                         :archived false
                                                         ;; alerts should all be migrated to notifications by now
                                                         :alert_condition nil)]
        ;; a trashed Dashboard keeps its triggers so restoring it resumes them; skip before opening a task run,
        ;; which nothing would complete since `pulse.send/send-pulse!` sends nothing for an archived Dashboard
        (if (pulse.db/dashboard-archived? (:dashboard_id pulse))
          (log/debugf "Dashboard of Pulse %d is archived, Skipping." pulse-id)
          (task-history/with-task-run (some-> (pulse.send/pulse->task-run-info pulse) (assoc :auto-complete false))
            (let [unreadable? (creator-cannot-read-dashboard? pulse)
                  notice?     (and unreadable? (models.pulse/unsubscribing-archives? pulse-id (:creator_id pulse)))
                  skip-reason (when (and unreadable? (not notice?))
                                "creator-cannot-read-dashboard")]
              (task-history/with-task-history {:task         "send-pulse"
                                               :task_details (cond-> {:pulse-id    pulse-id
                                                                      :channel-ids (seq channel-ids)}
                                                               skip-reason (assoc :skipped-reason skip-reason))}
                (log/debugf "Starting Pulse Execution: %d" pulse-id)
                (cond
                  skip-reason (do
                                (log/info "Skipping" {:pulse-id pulse-id :skip-reason skip-reason})
                                (when (channel.settings/email-configured?)
                                  (messages/send-subscription-not-sent-email!
                                   (get-in pulse [:creator :email]) pulse-id (:name pulse))))
                  notice?     (messages/send-unreadable-dashboard-subscription-email!
                               (get-in pulse [:creator :email]) pulse-id (:disable_links pulse))
                  :else       (pulse.send/send-pulse! pulse :channel-ids channel-ids :async? true))
                (log/debugf "Finished Pulse Execution: %d" pulse-id)
                :done))))
        (log/debugf "Pulse %d not found, Skipping." pulse-id))
      (catch Throwable e
        (log/errorf "Error sending Pulse %d to channel ids: %s: %s" pulse-id (str/join ", " channel-ids) (ex-message e))))))

; Clearing pulse channels is not done synchronously in order to support undoing feature.
(defn- clear-pulse-channels-no-recipients!
  "Delete PulseChannels that have no recipients and no channel set for a pulse, returns the channel ids that were deleted."
  [pulse-id]
  (tracing/with-span :tasks "task.pulse.clear-orphan-channels" {:pulse/id pulse-id}
    (when-let [ids-to-delete (seq
                              (for [channel (pulse.db/pulse-channels-without-recipients pulse-id)
                                    :when  (case (:channel_type channel)
                                             :email
                                             (empty? (get-in channel [:details :emails]))
                                             :slack
                                             (every? empty? ((juxt :channel :channel_id) (:details channel)))
                                             :http
                                             (nil? (:channel_id channel)))]
                                (:id channel)))]
      (log/infof "Deleting %d PulseChannels with id: %s due to having no recipients" (count ids-to-delete) (str/join ", " ids-to-delete))
      (models.pulse/remove-pulse-channels! (vec ids-to-delete))
      (set ids-to-delete))))

(defn- send-pulse!*
  "Do several things:
  - Clear PulseChannels that have no recipients and no channel set for a pulse
  - Send a pulse to a list of channels"
  [pulse-id channel-ids]
  (let [cleared-channel-ids         (clear-pulse-channels-no-recipients! pulse-id)
        to-send-channel-ids         (set/difference channel-ids cleared-channel-ids)
        to-send-enabled-channel-ids (pulse.db/enabled-pulse-channel-ids to-send-channel-ids)]
    (if (seq to-send-enabled-channel-ids)
      (send-pulse! pulse-id to-send-enabled-channel-ids)
      (log/infof "Skip sending pulse %d because all channels have no recipients" pulse-id))))

(task/defjob SendPulse
  "Triggers that send a pulse to a list of channels at a specific time"
  {:saved-class "metabase.pulse.task.send_pulses.SendPulse"
   :worktree-scope :main}
  [context]
  (let [{:strs [pulse-id channel-ids]} (qc/from-job-data context)
        ^JobExecutionContext ctx  context
        scheduled-fire-time       (.getScheduledFireTime ctx)
        fire-time                 (.getFireTime ctx)
        fire-instance-id          (.getFireInstanceId ctx)
        recovering?               (.isRecovering ctx)
        refire-count              (.getRefireCount ctx)
        trigger-key               (.. ctx getTrigger getKey getName)
        scheduler-id              (.. ctx getScheduler getSchedulerInstanceId)]
    (log/with-context {:quartz-fire-instance-id    fire-instance-id
                       :quartz-scheduled-fire-time (str scheduled-fire-time)
                       :quartz-fire-time           (str fire-time)
                       :quartz-recovering          recovering?
                       :quartz-refire-count        refire-count
                       :quartz-trigger-key         trigger-key
                       :quartz-scheduler-id        scheduler-id}
      (log/infof "SendPulse fired for pulse %d (trigger=%s, scheduled=%s, actual=%s, recovering=%s, refire=%d, scheduler=%s)"
                 pulse-id trigger-key scheduled-fire-time fire-time recovering? refire-count scheduler-id)
      (send-pulse!* pulse-id channel-ids))))

(task/defjob InitSendPulseTriggers
  "Find all notification subscriptions with cron schedules and create a trigger for each.
  Run once on startup.

  Context: Prior to 50, the SendPulse job has a single trigger that sends all pulses, but in #42316 We've
  changed it to one trigger per PulseChannel.
  We need this job so that users migrate from < 50 have all the triggers initiated properly.
  The fact that it runs on every startup is because we have no way to have it run only once.
  Ideally this should be a migration."
  {:saved-class "metabase.pulse.task.send_pulses.InitSendPulseTriggers"
   :concurrent? false
   :worktree-scope :main}
  [_context]
  (log/info "Initializing SendPulse triggers for dashboard subscriptions")
  (task.send-pulses-trigger/init-dashboard-subscription-triggers!))

;;; -------------------------------------------------- Task init ------------------------------------------------

(defmethod task/init! ::SendPulses [_]
  (let [send-pulse-job (jobs/build
                        (jobs/with-identity task.send-pulses-trigger/send-pulse-job-key)
                        (jobs/with-description "Send Pulse")
                        (jobs/of-type SendPulse)
                        (jobs/store-durably))
        init-job       (jobs/build
                        (jobs/of-type InitSendPulseTriggers)
                        (jobs/with-identity (jobs/key "metabase.task.send-pulses.init-send-pulse-triggers.job"))
                        (jobs/store-durably))
        init-trigger   (triggers/build
                        ;; run once on startup
                        (triggers/with-identity (triggers/key "metabase.task.send-pulses.init-send-pulse-triggers.trigger"))
                        (triggers/start-now))]
    (task/add-job! send-pulse-job)
    (task/schedule-task! init-job init-trigger)))
