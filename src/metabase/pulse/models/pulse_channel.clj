(ns metabase.pulse.models.pulse-channel
  (:require
   [medley.core :as m]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.audit-app.core :as audit]
   [metabase.change-log.core :as change-log]
   [metabase.eid-translation.spec :as eid-translation]
   [metabase.events.core :as events]
   [metabase.models.interface :as mi]
   [metabase.pulse.db :as pulse.db]
   [metabase.pulse.task.send-pulses-trigger :as task.send-pulses-trigger]
   [metabase.util :as u]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

;;; ------------------------------------------------------- Setup --------------------------------------------------------

(def days-of-week
  "Simple `vector` of the days in the week used for reference and lookups.

   NOTE: order is important here!!
         we use the same ordering as the clj-time `day-of-week` function (1 = Monday, 7 = Sunday) except
         that we are 0 based instead."
  [{:id "mon", :name "Mon"},
   {:id "tue", :name "Tue"},
   {:id "wed", :name "Wed"},
   {:id "thu", :name "Thu"},
   {:id "fri", :name "Fri"},
   {:id "sat", :name "Sat"},
   {:id "sun", :name "Sun"}])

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


(methodical/defmethod t2/table-name :model/PulseChannel [_model] :pulse_channel)
(methodical/defmethod t2/model-for-automagic-hydration [:default :pulse_channel] [_original-model _k] :model/PulseChannel)

(doto :model/PulseChannel
  (derive :metabase/model)
  (derive :hook/timestamped?)
  (derive :hook/entity-id)
  (derive ::mi/read-policy.always-allow)
  (derive ::mi/write-policy.superuser)
  (derive :hook/events))

(t2/deftransforms :model/PulseChannel
  {:details (mi/transform-encrypted-json "pulse_channel.details")
   :channel_type mi/transform-keyword
   :schedule_type mi/transform-keyword
   :schedule_frame mi/transform-keyword})

;;; ------------------------------------------------------- Hooks --------------------------------------------------------

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *archive-parent-pulse-when-last-channel-is-deleted*
  "Should we automatically archive a Pulse when its last `PulseChannel` is deleted? Normally we do, but this is disabled
  in [[update-notification-channels!]] which creates/deletes/updates several channels sequentially."
  true)

(t2/define-before-delete :model/PulseChannel
  [{pulse-id :pulse_id, pulse-channel-id :id :as pulse-channel}]
  ;; This function is called by [[metabase.pulse.models.pulse-channel/pre-delete]] when the `PulseChannel` is about to
  ;; be deleted. Archives `Pulse` if the channel being deleted is its last channel."
  (when *archive-parent-pulse-when-last-channel-is-deleted*
    (let [other-channels-count (pulse.db/other-pulse-channel-count pulse-id pulse-channel-id)]
      (when (zero? other-channels-count)
        (pulse.db/archive-pulse! pulse-id))))
  ;; it's best if this is done in after-delete, but toucan2 doesn't support that yet See toucan2#70S
  ;; remove this pulse from its existing trigger
  (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse-id pulse-channel :remove-pc-ids #{(:id pulse-channel)}))

(def ^:private schedule-columns
  "The columns that decide when a PulseChannel is sent."
  #{:schedule_type :schedule_hour :schedule_day :schedule_frame})

(t2/define-after-insert :model/PulseChannel
  [{:keys [pulse_id id] :as pulse-channel}]
  (u/prog1 pulse-channel
    (when (:enabled pulse-channel)
      (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse_id pulse-channel :add-pc-ids #{id}))))

(defn- update-send-pulse-triggers
  "Move the Quartz trigger of `pulse-channel`, a row an UPDATE writes, to its new schedule and enabled state."
  [{:keys [pulse_id id] :as pulse-channel}]
  ;; IT's really best if this is done in after-update
  (let [changes (t2/changes pulse-channel)]
    ;; if there are changes in schedule
    ;; better be done in after-update, but t2/changes isn't available in after-update yet See toucan2#129
    (when (some #(contains? changes %) schedule-columns)
      ;; need to remove this PC from the existing trigger
      (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse_id (t2/original pulse-channel)
                                                                     :remove-pc-ids #{(:id pulse-channel)})
      ;; create a new PC with the updated schedule
      (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse_id pulse-channel
                                                                     :add-pc-ids #{id}))
    (when (contains? changes :enabled)
      (if (:enabled changes)
        (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse_id pulse-channel
                                                                       :add-pc-ids #{(:id pulse-channel)})
        (task.send-pulses-trigger/update-send-pulse-trigger-if-needed! pulse_id (t2/original pulse-channel)
                                                                       :remove-pc-ids #{(:id pulse-channel)}))))
  pulse-channel)

(t2/define-before-update :model/PulseChannel
  [pulse-channel]
  (update-send-pulse-triggers pulse-channel))

;;; ----------------------------------------------------- Hydration -----------------------------------------------------

(methodical/defmethod t2/batched-hydrate [:default :recipients]
  [_model _k pcs]
  (when (seq pcs)
    (let [pcid->recipients (-> (group-by :pulse_channel_id
                                         (pulse.db/active-recipients-for-channels (map :id pcs)))
                               (update-vals #(map (fn [user] (dissoc user :pulse_channel_id)) %)))]
      (for [pc pcs]
        (assoc pc :recipients (concat
                               (for [email (get-in pc [:details :emails] [])]
                                 {:email email})
                               (get pcid->recipients (:id pc))))))))

(methodical/defmethod mi/to-json :model/PulseChannel
  "Don't include `:emails`, we use that purely internally"
  [pulse-channel json-generator]
  (next-method (m/dissoc-in pulse-channel [:details :emails]) json-generator))

;;; ------------------------------------------------------- Specs --------------------------------------------------------

(defmethod events/spec :model/PulseChannel
  [_model]
  {:create :event/pulse-channel-create
   :update :event/pulse-channel-update
   :delete :event/pulse-channel-delete})

(defmethod app-db-copy/spec :model/PulseChannel [_model]
  {:skip? false})

(defmethod change-log/spec :model/PulseChannel [_model]
  {:track [:pulse_id :channel_type :details :schedule_type :schedule_hour :schedule_day :schedule_frame :enabled
           :entity_id :channel_id]
   :skip  []})

(defmethod audit/spec :model/PulseChannel [_model]
  {:track          []
   :track-redacted [:channel_id :channel_type :details :enabled :pulse_id :schedule_day :schedule_frame
                    :schedule_hour :schedule_type]
   :skip           [:entity_id]
   :parent         {:model :model/Pulse, :key :pulse_id}})

(defmethod eid-translation/spec :model/PulseChannel [_model]
  {:names [:pulse-channel]})
