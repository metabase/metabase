(ns metabase.notification.recipients
  "The recipients of stored alerts and dashboard subscriptions as a reader may see them. [[hidden-user-ids]] runs the
  write's check `recipients-visible` on the stored recipients, as if the reader had added each of them.
  [[visible-notifications]] is the one way to put the recipients of a hydrated alert into a response, and
  `metabase.pulse.models.pulse/maybe-filter-pulses-recipients` the one way for a subscription: each returns the
  recipients that pass as plain maps.

  A response must hold only recipients that one of the two functions made plain maps. Two kinds of row show that neither
  ran: a `:model/NotificationRecipient`, and a `:model/User` in the `:recipients` of a subscription's channel. The JSON
  encoder refuses the first everywhere. [[check-filtered!]] and [[unfiltered-recipient-error]] find both, in a value or
  in the body of a response of a route that uses them."
  (:require
   [medley.core :as m]
   [metabase.models.interface :as mi]
   [metabase.notification.delivery :as delivery]
   [metabase.notification.write :as notification.write]
   [methodical.core :as methodical]
   [recognitum.core :as rek]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(rek/defproven RecipientView [viewer destinations]
  delivery/delivery
  (actor [] viewer)
  (destinations [] destinations)
  ;; on a read, every stored user recipient is judged as one the viewer adds
  (existing-destinations [] nil)
  (named-users [] nil)
  rek/checks
  (viewer [] (and (map? viewer) (pos-int? (:id viewer))))
  (destinations [] (sequential? destinations)))

(defn- view-draft
  [viewer destinations]
  (assoc (rek/draft RecipientView)
         ::viewer       viewer
         ::destinations (vec destinations)))

(defn- report-hidden-user-ids
  "The set of user ids that `report`, the report of a [[RecipientView]] check, hides. Throws when the report fails
  anything but users hidden by `recipients-visible`: a report that names no users does not mean that none are hidden."
  [report]
  (let [failed (:failed report)
        hidden (get-in failed [::delivery/recipients-visible :data :hidden])]
    (cond
      (true? report)
      #{}

      (and (= #{::delivery/recipients-visible} (set (keys failed))) (seq hidden))
      (set hidden)

      :else
      (throw (ex-info "Could not decide which recipients the viewer may see" {:report report})))))

(defn hidden-user-ids
  "For each of `destination-lists`, the destinations of one stored alert or subscription as [[delivery/delivery]]
  reads them, the set of user ids among their `:users` that `viewer`, a value of
  [[metabase.notification.models/current-viewer]], may not see, as the write's check `recipients-visible` judges them,
  in one run of the checks. Throws when the check cannot decide."
  [viewer destination-lists]
  (map report-hidden-user-ids
       (rek/check-all (mapv #(view-draft viewer %) destination-lists) delivery/recipients-visible)))

(defn- shown-recipient
  "`recipient` as a plain map, as `viewer` sees it: a group recipient without its members unless `viewer` is a
  superuser."
  [viewer recipient]
  (cond-> (into {} recipient)
    (not (:is_superuser viewer)) (m/update-existing :permissions_group dissoc :members)))

(defn- shown-recipients
  "`recipients`, of one handler, as `viewer` sees them: a vector of the [[shown-recipient]] of each whose `:user_id`
  is not in `hidden`."
  [recipients viewer hidden]
  (mapv #(shown-recipient viewer %) (remove (comp hidden :user_id) recipients)))

(defn- shown-notification
  "`notification` as `viewer` sees it: `:handlers` a vector, the `:recipients` of each handler that has them reduced to
  its [[shown-recipients]]."
  [viewer hidden notification]
  (assoc notification :handlers
         (mapv (fn [handler] (m/update-existing handler :recipients shown-recipients viewer hidden))
               (:handlers notification))))

(defn visible-notifications
  "`notifications`, hydrated, with the user recipients removed that `viewer`, a value of
  [[metabase.notification.models/current-viewer]], may not see, and every other recipient a plain map. With `keep?`,
  only the notifications for which `(keep? visible? notification)` is true, where `visible?` is true for a user id
  that the notification's check does not hide."
  ([viewer notifications]
   (visible-notifications viewer (constantly true) notifications))
  ([viewer keep? notifications]
   (for [[notification hidden] (map vector
                                    notifications
                                    (hidden-user-ids viewer (map notification.write/destinations notifications)))
         :when                 (keep? (complement hidden) notification)]
     (shown-notification viewer hidden notification))))

;;; ------------------------------------------- The guard -------------------------------------------

(def ^:private unfiltered-alert-message
  (str "Recipients of an alert reached the JSON encoder or a response without being filtered for the reader. This is a "
       "bug in Metabase's code, not in the request. A response must get the alert from "
       "metabase.notification.recipients/visible-notifications. A log or a task history must leave the recipients out."))

(def ^:private unfiltered-subscription-message
  (str "Recipients of a dashboard subscription reached the JSON encoder or a response without being filtered for the "
       "reader. This is a bug in Metabase's code, not in the request. A response must get the subscription from "
       "metabase.pulse.models.pulse/maybe-filter-pulses-recipients. A log or a task history must leave the recipients "
       "out."))

(defn- unfiltered-error
  [recipient]
  (if (t2/instance-of? :model/User recipient)
    (ex-info unfiltered-subscription-message {:status-code 500 :user-id (:id recipient)})
    (ex-info unfiltered-alert-message {:status-code 500 :recipient-id (:id recipient)})))

(methodical/defmethod mi/to-json :model/NotificationRecipient
  "Refuses to encode a recipient row anywhere: in a response, and also in a log or a task history. A response gets plain
  maps from [[visible-notifications]]."
  [recipient _json-generator]
  (throw (unfiltered-error recipient)))

(defn- user-row?
  [x]
  (t2/instance-of? :model/User x))

(defn- unfiltered-recipient
  "The recipient that `node`, one node of a value, shows unfiltered: `node` itself when it is a recipient row of an
  alert; the first user row in its value when it is the map entry `:recipients` of a subscription's channel, which the
  `:recipients` hydration fills with user rows; otherwise nil."
  [node]
  (cond
    (t2/instance-of? :model/NotificationRecipient node)
    node

    (and (map-entry? node) (= :recipients (key node)) (sequential? (val node)))
    (m/find-first user-row? (val node))))

(defn unfiltered-recipient-error
  "The 500 for the first recipient in `x`, an alert, a subscription, a response body or any other value, that skipped
  [[visible-notifications]] or `metabase.pulse.models.pulse/maybe-filter-pulses-recipients`; nil when `x` holds none."
  [x]
  (some->> (tree-seq coll? seq x)
           (some unfiltered-recipient)
           unfiltered-error))

(defn check-filtered!
  "`x` when it holds no recipient that skipped [[visible-notifications]] or
  `metabase.pulse.models.pulse/maybe-filter-pulses-recipients`; otherwise throws [[unfiltered-recipient-error]]."
  [x]
  (when-let [error (unfiltered-recipient-error x)]
    (throw error))
  x)
