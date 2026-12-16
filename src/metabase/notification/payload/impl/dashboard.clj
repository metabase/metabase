(ns metabase.notification.payload.impl.dashboard
  (:require
   [medley.core :as m]
   [metabase.channel.email.result-attachment :as email.result-attachment]
   [metabase.channel.render.core :as channel.render]
   [metabase.events.core :as events]
   [metabase.notification.db :as notification.db]
   [metabase.notification.payload.core :as notification.payload]
   [metabase.notification.payload.execute :as notification.execute]
   [metabase.notification.send :as notification.send]
   [metabase.parameters.shared :as shared.params]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.task-history.core :as task-history]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [toucan2.core :as t2]))

(defenterprise the-parameters
  "OSS way of getting filter parameters for a dashboard subscription"
  metabase-enterprise.dashboard-subscription-filters.parameter
  [_dashboard-subscription-params dashboard-params]
  dashboard-params)

(defn- parameters
  "Returns the list of parameters applied to a dashboard subscription, filtering out ones
  without a value"
  [dashboard-subscription-params dashboard-params]
  (filter
   shared.params/param-val-or-default
   (the-parameters dashboard-subscription-params dashboard-params)))

(defn- attachment-only?
  "True when every handler only sends attachments, and none needs the full dashboard for a PDF."
  [handlers]
  (boolean (and (seq handlers)
                (every? #(:attachment_only (:details %)) handlers)
                (not-any? #(:include_pdf (:details %)) handlers))))

(defn- attached-card-ids
  "Ids of the cards selected for attachment on a dashboard subscription."
  [dashboard-subscription]
  (->> (:dashboard_subscription_dashcards dashboard-subscription)
       (filter #(or (:include_csv %) (:include_xls %)))
       (into #{} (keep :card_id))))

(defn- top-level-parameters
  "Removes the parameters that a dashcard or heading in `parts` shows inline."
  [parameters parts]
  (let [inline-param-ids (into #{}
                               (comp (mapcat #(or (get-in % [:dashcard :visualization_settings :inline_parameters])
                                                  (:inline_parameters %)))
                                     (keep :id))
                               parts)]
    (remove (comp inline-param-ids :id) parameters)))

(defn- remove-empty-parts
  "Removes cards without rows, and each tab, with its title and text, whose cards all had no rows."
  [parts]
  (let [tab-title?  #(= :tab-title (:type %))
        card?       #(= :card (:type %))
        empty-card? #(and (card? %) (zero? (get-in % [:result :row_count] 0)))]
    (->> parts
         (reduce (fn [sections part]
                   (if (tab-title? part)
                     (conj sections [part])
                     (update sections (dec (count sections)) conj part)))
                 [[]])
         (remove (fn [[first-part :as section]]
                   (and (tab-title? first-part)
                        (some card? section)
                        (every? empty-card? (filter card? section)))))
         (apply concat)
         (remove empty-card?))))

(mu/defmethod notification.payload/payload :notification/dashboard
  [{:keys [creator_id payload handlers] :as _notification-info} :- ::notification.payload/Notification]
  (log/with-context {:dashboard_id (:dashboard_id payload)}
    (let [dashboard-id (:dashboard_id payload)
          dashboard    (t2/hydrate (notification.db/dashboard dashboard-id) :tabs)
          parameters   (parameters (:parameters payload) (:parameters dashboard))
          attached-ids (attached-card-ids payload)
          only-card-ids (when (attachment-only? handlers)
                          attached-ids)
          all-parts    (notification.execute/execute-dashboard dashboard-id creator_id parameters
                                                               {:dashboard         dashboard
                                                                :only-card-ids     only-card-ids
                                                                :attached-card-ids attached-ids})
          dashboard-parts (cond->> all-parts
                            (:skip_if_empty payload)
                            remove-empty-parts)
          attachment-parts (vec (email.result-attachment/assoc-attachment-booleans
                                 (:dashboard_subscription_dashcards payload)
                                 dashboard-parts))]
      {:dashboard_parts        dashboard-parts
       :timezone               (some->> dashboard-parts (some :card) channel.render/defaulted-timezone)
       :download_levels        (email.result-attachment/download-levels attachment-parts creator_id)
       :metadata_providers     (email.result-attachment/metadata-providers attachment-parts)
       :dashboard              dashboard
       :style                  {:color_text_dark   channel.render/color-text-dark
                                :color_text_light  channel.render/color-text-light
                                :color_text_medium channel.render/color-text-medium}
       :parameters             parameters
       :top_level_parameters   (top-level-parameters parameters all-parts)
       :dashboard_subscription payload})))

(mu/defmethod notification.payload/skip-reason :notification/dashboard
  [{:keys [payload] :as _noti-payload}]
  (let [{:keys [dashboard_parts dashboard_subscription]} payload]
    (when (and (:skip_if_empty dashboard_subscription)
               (every? notification.execute/is-card-empty? dashboard_parts))
      :empty)))

(mu/defmethod notification.payload/handler-skip-reason :notification/dashboard
  [{:keys [payload] :as _noti-payload} {:keys [details] :as _handler}]
  (let [{:keys [dashboard_parts dashboard_subscription]} payload]
    ;; an attachment-only email sends the attached cards only, so only those can make it worth sending. The payload's
    ;; skip reason covers a handler that sends the whole dashboard.
    (when (and (:skip_if_empty dashboard_subscription)
               (:attachment_only details)
               (not (:include_pdf details)))
      (let [attached-ids (attached-card-ids dashboard_subscription)]
        (when (every? notification.execute/is-card-empty?
                      (filter #(and (= :card (:type %))
                                    (contains? attached-ids (-> % :dashcard :card_id)))
                              dashboard_parts))
          :empty)))))

(defn handlers->audit-recipients
  "Given an handlers, return a list of recipients that can be used for auditing."
  [handlers]
  (->> handlers
       (mapcat :recipients)
       (map #(or (not-empty (select-keys (:user %) [:id :first_name :last_name :email]))
                 (get-in % [:details :value])))))

(defmethod notification.send/do-after-notification-sent :notification/dashboard
  [{:keys [id creator_id handlers] :as notification-info} notification-payload skipped? delivery-status]
  ;; clean up all the temp files that we created for this notification
  (try
    (notification.payload/cleanup-parts! (->> notification-payload :payload :dashboard_parts))
    (catch Exception e
      (log/warn "Error cleaning up temp files for notification" id (ex-message e))))
  (when-not skipped?
    (events/publish-event! :event/subscription-send
                           (m/assoc-some
                            {:id      id
                             :user-id creator_id
                             :object  (m/assoc-some
                                       {:recipients (handlers->audit-recipients handlers)
                                        :filters    (-> notification-info :payload :parameters)
                                        :status     delivery-status}
                                       :run_id (task-history/current-run-id))}
                            ;; A stored notification is audited under its own model and id; one built from a pulse
                            ;; leaves :model out and keeps the pulse's. This branch goes at cutover (GDGT-3668).
                            :model (when (t2/instance? notification-info) :model/Notification)))))
