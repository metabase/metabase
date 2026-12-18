(ns metabase.notification.api.recipients
  "Which recipients of a notification the current caller may see, hiding the rest on read and restoring them on update."
  (:require
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.notification.models :as models.notification]
   [metabase.permissions.core :as perms]
   [metabase.users.core :as users]
   [metabase.users.models.user :as user]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- group-restricted-caller?
  "Whether the current caller sees only the group recipients of the groups they belong to: a sandboxed, impersonated or
  tenant caller who is not a superuser."
  []
  (and (not api/*is-superuser?*)
       (or (perms/sandboxed-or-impersonated-user?)
           (some? (:tenant_id @api/*current-user*)))))

(defn- hidden-recipient-fn
  "A predicate on a recipient from `recipients`: true when the current caller may not see it. User recipients follow
  [[users/visible-user-ids]], group recipients [[group-restricted-caller?]], raw values are always visible."
  [recipients]
  (let [visible-user-ids (users/visible-user-ids (into [] (comp (keep :user_id) (distinct)) recipients))
        member-group-ids (when (group-restricted-caller?)
                           (user/group-ids api/*current-user-id*))]
    (fn hidden? [{:keys [user_id permissions_group_id] :as recipient}]
      (case (keyword (:type recipient))
        :notification-recipient/user  (not (contains? visible-user-ids user_id))
        :notification-recipient/group (and (some? member-group-ids)
                                           (not (contains? member-group-ids permissions_group_id)))
        false))))

(defn visible-user?
  "Whether the current caller may see the User `user-id` as a recipient, by the rule of [[hide-invisible-recipients]]."
  [user-id]
  (contains? (users/visible-user-ids [user-id]) user-id))

(defn- all-recipients [notifications]
  (into [] (comp (mapcat :handlers) (mapcat :recipients)) notifications))

(defn hide-invisible-recipients
  "`notifications`, hydrated, without the user and group recipients the current caller may not see."
  [notifications]
  (if api/*is-superuser?*
    notifications
    (let [hidden? (hidden-recipient-fn (all-recipients notifications))]
      (mapv (fn [notification]
              (m/update-existing notification :handlers
                                 (fn [handlers]
                                   (mapv #(m/update-existing % :recipients (fn [recipients] (into [] (remove hidden?) recipients)))
                                         handlers))))
            notifications))))

(def ^:private caller-user-keys
  "The keys of a hydrated User that a non-superuser sees."
  [:id :email :first_name :last_name :common_name])

(defn- trim-recipient [recipient]
  (-> recipient
      (m/update-existing :user #(some-> % (select-keys caller-user-keys)))
      (m/update-existing :permissions_group #(some-> % (select-keys [:id :name])))))

(defn trim-user-metadata
  "`notifications`, hydrated, with the creator and the user recipients cut to [[caller-user-keys]] and the group
  recipients to their id and name, unless the current caller is a superuser."
  [notifications]
  (if api/*is-superuser?*
    notifications
    (mapv (fn [notification]
            (-> notification
                (m/update-existing :creator #(some-> % (select-keys caller-user-keys)))
                (m/update-existing :handlers
                                   (fn [handlers]
                                     (mapv #(m/update-existing % :recipients (fn [rs] (mapv trim-recipient rs)))
                                           handlers)))))
          notifications)))

(defn strip-unreadable-payloads
  "`notifications`, hydrated, without the card or dashcards of the payload and the recipients of the handlers of those whose payload
  the current caller cannot read, which a creator or recipient may still fetch."
  [notifications]
  (if api/*is-superuser?*
    notifications
    (let [readable? (models.notification/payload-readable-fn notifications)]
      (mapv (fn [notification]
              (if (readable? notification)
                notification
                (-> notification
                    (m/update-existing :payload dissoc :card :dashboard_subscription_dashcards)
                    (m/update-existing :handlers (fn [handlers] (mapv #(dissoc % :recipients) handlers))))))
            notifications))))

(defn- assoc-caller-recipient-flags
  "`notifications`, hydrated, each with `:caller_is_recipient`, whether a user recipient is the current caller, and
  `:has_other_recipients`, whether any recipient is something else: another user, a group, an email address or a Slack
  channel, the caller's own address included. Only the recipients of active handlers count."
  [notifications]
  (let [caller? (fn [{:keys [user_id] :as recipient}]
                  (and (= :notification-recipient/user (keyword (:type recipient)))
                       (= api/*current-user-id* user_id)))]
    (mapv (fn [notification]
            (let [recipients (all-recipients [(update notification :handlers #(remove (comp false? :active) %))])]
              (assoc notification
                     :caller_is_recipient  (boolean (some caller? recipients))
                     :has_other_recipients (boolean (some (complement caller?) recipients)))))
          notifications)))

(defn for-caller
  "`notifications`, hydrated, as the current caller may see them: with `:can_write` and [[assoc-caller-recipient-flags]]
  from all their recipients, then [[strip-unreadable-payloads]], [[hide-invisible-recipients]] and
  [[trim-user-metadata]]."
  [notifications]
  (-> notifications
      (t2/hydrate :can_write)
      assoc-caller-recipient-flags
      strip-unreadable-payloads
      hide-invisible-recipients
      trim-user-metadata))

(defn restore-hidden-recipients
  "`body`, the update of the hydrated `existing` notification, with back in the handlers that carry `:recipients` the
  recipients of `existing` that [[hide-invisible-recipients]] hid from the current caller, so that a read followed by an
  update does not delete them."
  [body existing]
  (if api/*is-superuser?*
    body
    (let [hidden?        (hidden-recipient-fn (all-recipients [existing]))
          id->hidden     (into {}
                               (keep (fn [{:keys [id recipients]}]
                                       (when-let [hidden (not-empty (filter hidden? recipients))]
                                         [id (mapv #(select-keys % [:id :type :user_id :permissions_group_id :details]) hidden)])))
                               (:handlers existing))]
      (if (empty? id->hidden)
        body
        (m/update-existing body :handlers
                           (fn [handlers]
                             (mapv (fn [handler]
                                     (if-let [hidden (and (contains? handler :recipients) (get id->hidden (:id handler)))]
                                       (update handler :recipients #(into (vec %) hidden))
                                       handler))
                                   handlers)))))))
