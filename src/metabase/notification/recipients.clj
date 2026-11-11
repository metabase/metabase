(ns metabase.notification.recipients
  "The recipients of stored alerts as a reader may see them. [[visible-notifications]] is the one way to put the
  recipients of a hydrated alert into a response: it runs the write's check `recipients-visible` on the stored
  recipients, as if the reader had added each of them, and returns the recipients that pass as plain maps."
  (:require
   [medley.core :as m]
   [metabase.notification.delivery :as delivery]
   [metabase.notification.write :as notification.write]
   [recognitum.core :as rec]))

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
