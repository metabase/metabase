(ns metabase.notification.broken-subscriptions
  "Dashboard notifications whose stored filters no longer exist on their Dashboard."
  (:require
   [clojure.string :as str]
   [metabase.api.common :as api]
   [metabase.app-db.core :as app-db]
   [metabase.channel.email.messages :as messages]
   [metabase.models.interface :as mi]
   [metabase.notification.api.recipients :as recipients]
   [metabase.notification.db :as notification.db]
   [metabase.notification.models :as models.notification]
   [metabase.request.core :as request]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- bad-parameters
  "The stored parameters of `notification` whose id is not among `dashboard-param-ids`, one without an id included."
  [dashboard-param-ids notification]
  (filterv (fn [{param-id :id}] (not (contains? dashboard-param-ids param-id)))
           (get-in notification [:payload :parameters])))

(defn- affected-users
  "The rows the email lists as subscribers of `notification`, hydrated: each user and email address of an email
  handler, a group by its name, without its members, and the channel of a Slack handler."
  [notification]
  (into []
        (mapcat (fn [{:keys [channel_type recipients]}]
                  (case channel_type
                    :channel/email
                    (for [{:keys [type user details permissions_group]} recipients
                          :let [row (case type
                                      :notification-recipient/user      (when user
                                                                          (assoc user :recipient (:common_name user)))
                                      :notification-recipient/group     {:recipient (:name permissions_group)}
                                      :notification-recipient/raw-value {:recipient (:value details)}
                                      nil)]
                          :when row]
                      (assoc row :notification-type :email))

                    :channel/slack
                    (for [{:keys [details]} recipients]
                      {:notification-type :slack
                       :recipient         (:value details)})

                    nil)))
        (:handlers notification)))

(defn- handler-recipient-count
  "The number of destinations the active handler `handler`, hydrated with its `:recipients`, reaches: an email handler
  its users and email addresses, and each group once, a Slack handler its channel when set."
  [{:keys [channel_type recipients]}]
  (case channel_type
    :channel/email (count (remove #(and (= :notification-recipient/user (:type %)) (nil? (:user %))) recipients))
    :channel/slack (if (some #(seq (get-in % [:details :value])) recipients) 1 0)
    0))

(defn- delivery
  "`{:channels :recipient-count}` of `notification`, hydrated, as the current user may see its recipients: the
  distinct types of its active handlers that reach a destination, and the destinations they reach."
  [notification]
  (let [counts (for [handler (:handlers notification)
                     :when   (:active handler)
                     :let    [n (handler-recipient-count handler)]
                     :when   (pos? n)]
                 [(keyword (name (:channel_type handler))) n])]
    {:channels        (vec (distinct (map first counts)))
     :recipient-count (transduce (map second) + counts)}))

(defn- archived-notification
  "What a caller may report about the broken `notification`, once it is archived: `{:id :creator-name :parameters
  :channels :recipient-count :already-broken? :readable?}`, or only `{:readable? false}` when the current user can't
  read it. `visible` is `notification` as the current user may see its recipients.
  The `:parameters` are the missing filters the update removed, named as the Dashboard named them before it, or
  every missing filter when it removed none."
  [original-dashboard-params {:keys [id creator bad-parameters visible readable?]}]
  (if-not readable?
    {:readable? false}
    (let [removed         (filterv #(contains? original-dashboard-params (:id %)) bad-parameters)
          already-broken? (empty? removed)
          missing         (if already-broken? bad-parameters removed)
          dashboard-param (fn [{:keys [id]}]
                            (let [param-name (get-in original-dashboard-params [id :name])]
                              {:id id, :name (if (str/blank? param-name) id param-name)}))]
      (merge {:id              id
              :creator-name    (:common_name creator)
              :parameters      (if already-broken?
                                 (mapv #(select-keys % [:id :name]) missing)
                                 (mapv dashboard-param missing))
              :already-broken? already-broken?
              :readable?       true}
             (delivery visible)))))

(defn- broken-notifications
  "The active dashboard notifications of `dashboard`, hydrated, with a stored filter that is not in `param-ids`, each
  with its `:bad-parameters`."
  [{dashboard-id :id} param-ids]
  (when-some [notifications (not-empty (vec (notification.db/active-dashboard-notifications-for-dashboards [dashboard-id])))]
    (seq (keep (fn [notification]
                 (let [bad (bad-parameters param-ids notification)]
                   (when (seq bad)
                     (assoc notification :bad-parameters bad))))
               ;; not `hydrate-notification`, whose output schema rejects a stored parameter without an id, which counts as broken
               (t2/hydrate notifications :creator :payload [:handlers :channel :template [:recipients :recipients-detail]])))))

(defn- send-in-background!
  "Call `f` on a background thread. Tests replace this to run `f` at once, where the notifications are scheduled."
  [f]
  (future-call f))

(defn- notifications-by-reader
  "The `broken` notifications each reader is emailed about, keyed by user id: the dashboard's creator about all of them,
  each notification's creator about theirs."
  [dashboard-creator broken]
  (reduce (fn [acc notification]
            (reduce #(update %1 %2 (fnil conj []) notification)
                    acc
                    (distinct (keep :id [(:creator notification) dashboard-creator]))))
          (sorted-map)
          broken))

(defn- send-to-reader!
  "Email the user `reader-id` about each of `notifications`, listing only the recipients the API would show them: none
  of a notification they can't read, and of the rest what [[recipients/for-caller]] leaves. A notification that fails
  is logged, and the others still go out."
  [{:keys [dashboard-id] :as dashboard-info} reader-id notifications]
  (let [log-failure (fn [e notification-id]
                      (log/errorf e "Failed to notify user %d of broken dashboard notification %d on dashboard %d"
                                  reader-id notification-id dashboard-id))]
    (try
      (request/with-current-user reader-id
        (let [readable (filterv mi/can-read? (t2/hydrate notifications :can_read))
              id->seen (into {} (map (juxt :id identity)) (when (seq readable) (recipients/for-caller readable)))]
          (doseq [notification notifications]
            (try
              (messages/send-broken-subscription-notification!
               (assoc dashboard-info
                      :recipient      @api/*current-user*
                      :pulse-creator  (:creator notification)
                      :affected-users (some-> (id->seen (:id notification)) affected-users)
                      :bad-parameters (:bad-parameters notification)
                      :disable_links  (get-in notification [:payload :disable_links])))
              (catch Throwable e
                (log-failure e (:id notification)))))))
      (catch Throwable e
        (log-failure e (:id (first notifications)))))))

(defn handle-broken-dashboard-notifications!
  "Archive every active dashboard notification on `dashboard-id` with a stored filter that no longer exists on the
  dashboard, and email its creator and the dashboard's creator, each separately, as a broken subscription.
  Must run after the update. Takes the dashboard's `:resolved-params` from before it as `original-dashboard-params`.
  Sends the emails on a background thread once the surrounding transaction commits, or at once outside one, so an
  update that rolls back sends none. A notification that fails is logged, not thrown, and the others still go out.
  Returns, in id order, what [[archived-notification]] describes for each archived notification."
  [dashboard-id original-dashboard-params]
  (when (seq original-dashboard-params)
    (when-let [dashboard (notification.db/dashboard-for-broken-subscriptions dashboard-id)]
      (let [{:keys [resolved-params creator]} (t2/hydrate dashboard :resolved-params :creator)
            broken        (vec (broken-notifications dashboard (set (keys resolved-params))))
            visible       (when (seq broken) (recipients/hide-invisible-recipients broken))
            readable      (when (seq broken) (t2/hydrate broken :can_read))
            archived      (mapv (fn [notification visible-notification readable-notification]
                                  (archived-notification original-dashboard-params
                                                         (assoc notification
                                                                :visible visible-notification
                                                                :readable? (mi/can-read? readable-notification))))
                                broken visible readable)
            dashboard-info {:dashboard-id      dashboard-id
                            :dashboard-name    (:name dashboard)
                            :dashboard-creator (select-keys creator [:first_name :last_name :email :common_name])}]
        (when (seq broken)
          (models.notification/update-notifications! (mapv #(hash-map :id (:id %) :active false) broken))
          (app-db/do-after-commit
           #(send-in-background!
             (fn []
               (doseq [[reader-id notifications] (notifications-by-reader creator broken)]
                 (send-to-reader! dashboard-info reader-id notifications))))))
        archived))))
