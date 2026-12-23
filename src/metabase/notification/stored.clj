(ns metabase.notification.stored
  "The sealed value of a notification as it is stored. [[StoredNotification]] holds a whole notification as nested
  maps in the shape of its tables: the Notification columns, `:payload` (a card notification's settings),
  `:subscriptions`, and `:handlers`, each with `:recipients` and an optional inline `:template` or `:channel`."
  (:require
   ;; registers the dashboard schema that the card schema refers to, which [[StoredNotification]] builds at load
   [metabase.dashboards.schema]
   [metabase.notification.db :as notification.db]
   [metabase.notification.schema :as notification.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli.registry :as mr]
   [metabase.util.recognitum :as u.rec]
   [metabase.util.recognitum.malli :as mrec]
   [recognitum.core :as rek]))

(set! *warn-on-reflection* true)

(def ^:private stored-columns
  "The columns of each row of a stored notification, by row: the columns its writers set. A column with no entry in
  the map part of its table schema is checked by the row's type."
  {:notification {:required [:payload_type] :optional [:id :active :creator_id :internal_id :payload_id]}
   :payload      {:required [:card_id] :optional [:id :send_condition :send_once :disable_links]}
   :subscription {:required [:type] :optional [:id :event_name :cron_schedule :ui_display_type]}
   :handler      {:required [:channel_type] :optional [:id :channel_id :template_id :active]}
   :recipient    {:required [:type] :optional [:id :user_id :permissions_group_id :details]}})

(def ^:private keyword-columns
  #{:payload_type :send_condition :type :event_name :ui_display_type :channel_type})

(defn- stored-row
  "`m`, a row in the API's shape, as a stored notification holds a row of kind `row`: only the [[stored-columns]] of
  `row` that `m` holds, keyword columns as keywords. A nil `:cron_schedule` is left out, since only a cron subscription
  has one."
  [row m]
  (cond-> (u.rec/stored-row (stored-columns row) keyword-columns m)
    (nil? (:cron_schedule m)) (dissoc :cron_schedule)))

(defn- row-schema
  [row table-schema & children]
  (apply u.rec/row-schema (stored-columns row) table-schema children))

(mr/def ::StoredNotification
  "A notification as a [[StoredNotification]] holds it: its columns, `:payload` (a card notification's settings),
  `:subscriptions`, and `:handlers`, each with `:recipients` and an optional inline `:template` or `:channel`."
  (row-schema :notification (into [:map] (notification.schema/notification-entries {:with-id? true}))
              [:payload {:optional true} (row-schema :payload (notification.schema/notification-card-schema {:with-id? true}))]
              [:subscriptions [:sequential (row-schema :subscription (notification.schema/notification-subscription-schema {:with-id? true}))]]
              [:handlers [:sequential (row-schema :handler ::notification.schema/notification-handler
                                                  [:recipients [:sequential (row-schema :recipient (notification.schema/notification-recipient-schema {:with-id? true}))]]
                                                  [:template {:optional true} :map]
                                                  [:channel {:optional true} :map])]]))

(defn- schema-failure
  "The explanation of [[mrec/schema-check]] when `row` does not fit `schema`, else nil."
  [[schema row]]
  (let [result (mrec/schema-check schema row)]
    (when-not (true? result) result)))

(mrec/defproven StoredNotification [notification :- ::StoredNotification]
  rek/checks
  (payload-type-columns []
    "the notification's columns fit its payload type"
    (mrec/schema-check notification.schema/notification-by-payload-type notification))

  (type-columns []
    "the columns of each recipient and each subscription fit its type"
    ;; the first failing row's explanation
    (or (some schema-failure
              (concat (for [handler (:handlers notification), recipient (:recipients handler)] [notification.schema/recipient-by-type recipient])
                      (for [subscription (:subscriptions notification)] [notification.schema/subscription-by-type subscription])))
        true))

  (payload-matches-payload-type []
    "a card notification has card settings, and no other notification has them"
    (= (= :notification/card (:payload_type notification))
       (contains? notification :payload)))

  (template-matches-channel-type []
    "each handler's template, stored or inline, is for the handler's channel type"
    (let [handlers  (:handlers notification)
          templates (rek/fetch-each notification.db/channel-templates-by-id (vec (distinct (keep :template_id handlers))))]
      (u.rec/every-or-failing :handlers
                              (fn [{:keys [channel_type template template_id]}]
                                (and (or (nil? template) (= channel_type (keyword (:channel_type template))))
                                     (or (nil? template_id)
                                         (= channel_type (keyword (:channel_type (get templates template_id)))))))
                              handlers))))

(defn- with-stored-template-id
  "`handler` with the `:template_id` its stored row gets. A handler with an inline template has none: the template's
  id is assigned when it is written. A handler of `template-ids`, a map from the id of each existing handler that has
  a template to the template's id, gets nil when it has no inline template and names no other template by id: an
  update deletes a stored handler's template when its new body has none, and clears its id."
  [template-ids {:keys [id template template_id] :as handler}]
  (cond-> handler
    (map? template)
    (dissoc :template_id)

    (and (nil? template) (contains? template-ids id) (contains? #{nil (template-ids id)} template_id))
    (assoc :template_id nil)))

(defn- stored-handler
  "`handler`, a handler in the API's shape, as a stored notification holds it: its columns, `:recipients`, and an
  inline `:template` or `:channel`. `template-ids` is as in [[with-stored-template-id]]."
  [template-ids {:keys [template channel recipients] :as handler}]
  (cond-> (assoc (stored-row :handler (with-stored-template-id template-ids handler))
                 :recipients (mapv #(stored-row :recipient %) recipients))
    (map? template) (assoc :template template)
    (map? channel)  (assoc :channel channel)))

(defn stored-notification-draft
  "A draft of a [[StoredNotification]] from `notification`, a notification map in the API's shape: its own columns,
  plus `:payload` (a card notification's settings), `:subscriptions`, and `:handlers`, each with `:recipients` and an
  optional inline `:template` or `:channel`. Keys of a row that are not its columns are dropped. `existing` is the
  hydrated notification an update writes over."
  ([notification]
   (stored-notification-draft notification nil))
  ([{:keys [payload subscriptions handlers] :as notification} existing]
   (let [template-ids (into {} (comp (filter :template) (map (juxt :id :template_id))) (:handlers existing))]
     (assoc (rek/draft StoredNotification)
            ::notification
            (cond-> (assoc (stored-row :notification notification)
                           :subscriptions (mapv #(stored-row :subscription %) subscriptions)
                           :handlers      (mapv #(stored-handler template-ids %) handlers))
              (= :notification/card (keyword (:payload_type notification)))
              (assoc :payload (stored-row :payload (or payload {}))))))))

(defn stored-notification->map
  "The notification map that the sealed [[StoredNotification]] `stored` holds."
  [stored]
  (::notification stored))

(def messages
  "Translated messages for the checks of [[StoredNotification]], by check id: each a fn of the check's failure data."
  {::notification                  (fn [data] (tru "Invalid notification: {0}" (u.rec/explanation-text data)))
   ::template-matches-channel-type (fn [_] (tru "The template is for a different channel than the destination."))
   ::payload-matches-payload-type  (fn [_] (tru "A card notification needs its card settings."))
   ::payload-type-columns          (fn [data]
                                     (tru "The notification is not valid for its type: {0}" (u.rec/explanation-text data)))
   ::type-columns                  (fn [data]
                                     (tru "A schedule or recipient is not valid for its type: {0}" (u.rec/explanation-text data)))})

(defn seal-stored-notification
  "Seal [[stored-notification-draft]] of `notification`, or throw an HTTP error for the first failed check."
  [notification]
  (u.rec/seal! (stored-notification-draft notification) messages))
