(ns metabase.notification.recipients
  "The recipients of stored alerts as a reader may see them. [[visible-notifications]] is the one way to put the
  recipients of a hydrated alert into a response: it runs the write's check `recipients-visible` on the stored
  recipients, as if the reader had added each of them, and returns the recipients that pass as plain maps.
  [[show-every-recipient]] is the named exception, for code whose response must hold every recipient.

  A recipient that neither function made a plain map is a `:model/NotificationRecipient` row, and a response may not
  hold one: the JSON encoder refuses it, and [[check-filtered!]] and [[unfiltered-recipient-error]] find it in a
  converter's input or a whole response body."
  (:require
   [medley.core :as m]
   [metabase.models.interface :as mi]
   [metabase.notification.delivery :as delivery]
   [metabase.notification.write :as notification.write]
   [methodical.core :as methodical]
   [recognitum.core :as rec]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(rec/defproven RecipientView [viewer destinations]
  delivery/delivery
  (actor [] viewer)
  (destinations [] destinations)
  ;; on a read, every stored user recipient is judged as one the viewer adds
  (existing-destinations [] nil)
  rec/checks
  (viewer [] (and (map? viewer) (pos-int? (:id viewer))))
  (destinations [] (sequential? destinations)))

(defn- view-draft
  [viewer notification]
  (assoc (rec/draft RecipientView)
         ::viewer       viewer
         ::destinations (vec (notification.write/destinations notification))))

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

(defn- hidden-user-ids
  "For each of `notifications`, hydrated, the set of user ids among its recipients that `viewer` may not see, as the
  write's check `recipients-visible` judges them, in one run of the checks."
  [viewer notifications]
  (map report-hidden-user-ids
       (rec/check-all (mapv #(view-draft viewer %) notifications) delivery/recipients-visible)))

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
   (for [[notification hidden] (map vector notifications (hidden-user-ids viewer notifications))
         :when                 (keep? (complement hidden) notification)]
     (shown-notification viewer hidden notification))))

(defn- plain-maps
  [rows]
  (mapv #(into {} %) rows))

(defn show-every-recipient
  "`notification`, hydrated, with every recipient a plain map: none removed, and no check run. The named exception to
  [[visible-notifications]], for code whose response must hold every recipient whatever the reader may see. `reason`
  is a literal string that says why."
  [reason notification]
  (assert (and (string? reason) (seq reason)))
  (assoc notification :handlers
         (mapv (fn [handler] (m/update-existing handler :recipients plain-maps))
               (:handlers notification))))

;;; ------------------------------------------- The guard -------------------------------------------

(def ^:private unfiltered-message
  (str "A response held recipients of an alert that were not filtered for the reader. This is a bug in the code that "
       "built the response, not in the request: that code must get the alert from "
       "metabase.notification.recipients/visible-notifications, or name its reason with show-every-recipient."))

(defn- unfiltered-error
  [recipient]
  (ex-info unfiltered-message {:status-code 500 :recipient-id (:id recipient)}))

(methodical/defmethod mi/to-json :model/NotificationRecipient
  "A recipient row that reaches the JSON encoder skipped [[visible-notifications]] and [[show-every-recipient]]."
  [recipient _json-generator]
  (throw (unfiltered-error recipient)))

(defn unfiltered-recipient-error
  "The 500 for the first recipient row in `x`, a notification, a response body or any other value, that skipped
  [[visible-notifications]] and [[show-every-recipient]]; nil when `x` holds none."
  [x]
  (some->> (tree-seq coll? seq x)
           (m/find-first #(t2/instance-of? :model/NotificationRecipient %))
           unfiltered-error))

(defn check-filtered!
  "`x` when it holds no recipient row that skipped [[visible-notifications]] and [[show-every-recipient]]; otherwise
  throws [[unfiltered-recipient-error]]."
  [x]
  (when-let [error (unfiltered-recipient-error x)]
    (throw error))
  x)
