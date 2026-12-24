(ns metabase.notification.stored
  "The sealed value of a notification as it is stored. [[StoredNotification]] holds a whole notification as nested
  maps in the shape of its tables: the Notification columns, `:payload` (the settings of a card or a dashboard
  notification), `:subscriptions`, and `:handlers`, each with `:recipients` and an optional inline `:template` or
  `:channel`. Its checks hold for every writer, and judge the whole value."
  (:require
   [medley.core :as m]
   ;; registers the dashboard schema that the card schema refers to, which [[StoredNotification]] builds at load
   [metabase.dashboards.schema]
   [metabase.notification.schema :as notification.schema]
   [metabase.util.cron :as u.cron]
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
   :card         {:required [:card_id] :optional [:id :send_condition :send_once :disable_links]}
   :dashboard    {:required [:dashboard_id] :optional [:id :parameters :skip_if_empty :disable_links
                                                       :dashboard_subscription_dashcards]}
   :subscription {:required [:type] :optional [:id :event_name :cron_schedule :ui_display_type]}
   :handler      {:required [:channel_type] :optional [:id :channel_id :template_id :active :details]}
   :recipient    {:required [:type] :optional [:id :user_id :permissions_group_id :details]}})

(def ^:private keyword-columns
  #{:payload_type :send_condition :type :event_name :ui_display_type :channel_type})

(def ^:private payload-type->row
  "The kind of row in [[stored-columns]] that holds the payload of a notification of each payload type that has one."
  {:notification/card      :card
   :notification/dashboard :dashboard})

(defn- stored-row
  "`m`, a row in the API's shape, as a stored notification holds a row of kind `row`: only the [[stored-columns]] of
  `row` that `m` holds, keyword columns as keywords. A nil `:cron_schedule` is left out, since only a cron subscription
  has one, and a nil `:active` or `:creator_id` too, since it then keeps its value or gets the default."
  [row m]
  (m/remove-kv (fn [k v] (and (nil? v) (contains? #{:cron_schedule :active :creator_id} k)))
               (u.rec/stored-row (stored-columns row) keyword-columns m)))

(defn- row-schema
  [row table-schema & children]
  (apply u.rec/row-schema (stored-columns row) table-schema children))

(def ^:private payload-schemas
  "The schema of the `:payload` of a stored notification, by payload type."
  {:notification/card      (row-schema :card (notification.schema/notification-card-schema {:with-id? true}))
   :notification/dashboard (row-schema :dashboard (notification.schema/notification-dashboard-schema {:with-id? true}))})

(mr/def ::StoredNotification
  "A notification as a [[StoredNotification]] holds it: its columns, `:payload` (the settings of a card or a dashboard
  notification), `:subscriptions`, and `:handlers`, each with `:recipients` and an optional inline `:template` or
  `:channel`."
  (row-schema :notification (into [:map] (notification.schema/notification-entries {:with-id? true}))
              [:payload {:optional true} :map]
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

(defn- dashboard-notification?
  [notification]
  (= :notification/dashboard (:payload_type notification)))

(defn- recipient-types
  "The types of the recipients of the handlers of `notification`."
  [notification]
  (into #{} (comp (mapcat :recipients) (map :type)) (:handlers notification)))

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

  (payload-fits-payload-type []
    "a card or dashboard notification has the settings of its kind, and no other notification has settings"
    (if-let [schema (payload-schemas (:payload_type notification))]
      (mrec/schema-check schema (:payload notification))
      (not (contains? notification :payload))))

  (content-has-no-event-schedule []
    "a card or dashboard notification is not sent on a system event"
    (or (not (contains? payload-schemas (:payload_type notification)))
        (every? #(= :notification-subscription/cron (:type %)) (:subscriptions notification))))

  (dashboard-schedule [content-has-no-event-schedule]
    "a dashboard notification has one schedule, which the schedule picker can show"
    (or (not (dashboard-notification? notification))
        (let [[subscription & more] (:subscriptions notification)]
          (and (some? subscription)
               (nil? more)
               (boolean (u.cron/representable-schedule? (:cron_schedule subscription)))))))

  (dashboard-without-webhook []
    "a dashboard notification has no webhook"
    (or (not (dashboard-notification? notification))
        (not-any? #(= :channel/http (:channel_type %)) (:handlers notification))))

  (dashboard-without-groups []
    "a dashboard notification has no permissions group as a recipient"
    (or (not (dashboard-notification? notification))
        (not (contains? (recipient-types notification) :notification-recipient/group))))

  (dashboard-without-template-recipients []
    "a dashboard notification has no recipient that a template gives"
    (or (not (dashboard-notification? notification))
        (not (contains? (recipient-types notification) :notification-recipient/template))))

  (dashboard-without-templates []
    "a dashboard notification has no template of its own"
    (or (not (dashboard-notification? notification))
        (not-any? #(or (:template_id %) (:template %)) (:handlers notification)))))

(defn- with-stored-template-id
  "`handler` with the `:template_id` that its stored row gets. `template-ids` maps the id of each existing handler that
  has a template to the id of that template.
  - With an inline template, no `:template_id`: the template gets its id when it is written.
  - An existing handler with a template, when `handler` has no inline template and names no other template by id: nil,
    because the update deletes the old template.
  - Otherwise, the `:template_id` it has."
  [template-ids {:keys [id template template_id] :as handler}]
  (cond-> handler
    (map? template)
    (dissoc :template_id)

    (and (nil? template) (contains? template-ids id) (contains? #{nil (template-ids id)} template_id))
    (assoc :template_id nil)))

(defn recipient-key
  "What tells two recipients of a handler apart: the same key sends to the same address."
  [recipient]
  [(keyword (:type recipient)) (:user_id recipient) (:permissions_group_id recipient) (not-empty (:details recipient))])

(defn- stored-handler
  "`handler`, a handler in the API's shape, as a stored notification holds it: its columns, `:recipients`, the first of
  each set with one [[recipient-key]], and an inline `:template` or `:channel`. `template-ids` is as in
  [[with-stored-template-id]]."
  [template-ids {:keys [template channel recipients] :as handler}]
  (cond-> (assoc (stored-row :handler (with-stored-template-id template-ids handler))
                 :recipients (into [] (comp (m/distinct-by recipient-key) (map #(stored-row :recipient %))) recipients))
    (map? template) (assoc :template template)
    (map? channel)  (assoc :channel channel)))

(defn stored-notification-draft
  "A draft of a [[StoredNotification]] from `notification`, a notification map in the API's shape: its own columns,
  plus `:payload`, `:subscriptions`, and `:handlers`, each with `:recipients` and an optional inline `:template` or
  `:channel`. Keys of a row that are not its columns are dropped. An update writes over `existing`, a hydrated
  notification; a column that its payload leaves out keeps its value."
  ([notification]
   (stored-notification-draft notification nil))
  ([{:keys [payload payload_type subscriptions handlers] :as notification} existing]
   (let [template-ids (into {} (comp (filter :template) (map (juxt :id :template_id))) (:handlers existing))
         payload-row  (payload-type->row (keyword payload_type))]
     (assoc (rek/draft StoredNotification)
            ::notification
            (cond-> (assoc (stored-row :notification notification)
                           :subscriptions (mapv #(stored-row :subscription %) subscriptions)
                           :handlers      (mapv #(stored-handler template-ids %) handlers))
              payload-row (assoc :payload (stored-row payload-row (or payload {}))))))))

(defn ->map
  "The notification map that the sealed [[StoredNotification]] `stored` holds."
  [stored]
  (::notification stored))

(def messages
  "Translated messages for the checks of [[StoredNotification]], by check id: each a fn of the check's failure data."
  {::notification                          (fn [data] (tru "Invalid notification: {0}" (u.rec/explanation-text data)))
   ::payload-fits-payload-type             (fn [data] (tru "Invalid notification payload: {0}" (u.rec/explanation-text data)))
   ::payload-type-columns                  (fn [data]
                                             (tru "The notification is not valid for its type: {0}" (u.rec/explanation-text data)))
   ::type-columns                          (fn [data]
                                             (tru "A schedule or recipient is not valid for its type: {0}" (u.rec/explanation-text data)))
   ::content-has-no-event-schedule         (fn [_] (tru "Card and dashboard notifications cannot have system-event subscriptions."))
   ::dashboard-schedule                    (fn [_] (tru "Dashboard notifications need exactly one hourly, daily, weekly or monthly schedule."))
   ::dashboard-without-webhook             (fn [_] (tru "Dashboard notifications cannot use an http channel."))
   ::dashboard-without-groups              (fn [_] (tru "Dashboard notifications cannot have group recipients."))
   ::dashboard-without-template-recipients (fn [_] (tru "Dashboard notifications cannot have template recipients."))
   ::dashboard-without-templates           (fn [_] (tru "Dashboard notifications cannot have a custom template."))})

(defn seal-stored-notification
  "Seal [[stored-notification-draft]] of `notification`, or throw an HTTP error for the first failed check."
  [notification]
  (u.rec/seal! (stored-notification-draft notification) messages))
