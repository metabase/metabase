(ns ^{:instrument/args true} metabase.pulse.db
  "Application database queries for the pulse module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself (model definitions still use `toucan2.core`)."
  (:require
   [malli.util :as mut]
   [metabase.app-db.core :as app-db]
   [metabase.change-log.core :as change-log]
   [metabase.collections.listing :as collections.listing]
   [metabase.collections.models.collection :as collection]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.pulse.schema :as pulse.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn cards
  "The Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched #(t2/select :model/Card :id [:in %]) card-ids))

(mu/defn collection
  "The Collection with `collection-id`, or nil."
  [collection-id :- ::lib.schema.id/collection]
  (t2/select-one :model/Collection :id collection-id))

(mu/defn card-queries
  "The queries of the Cards with `card-ids`, by Card id."
  [card-ids :- [:set ::lib.schema.id/card]]
  ;; Written out by hand rather than using `metabase.queries.core/card-query-info`: `queries` already uses
  ;; `pulse`, so requiring it back would add a module cycle for one query. Keep in sync with
  ;; `metabase.queries.card-schema/schema-upgrade-triggers`.
  (app-db/select-batched-map #(t2/select-pk->fn :dataset_query
                                                [:model/Card :id :dataset_query :card_schema :type
                                                 :result_metadata :dimensions :dimension_mappings]
                                                :id [:in %])
                             card-ids))

(mu/defn dashboard
  "The Dashboard with `dashboard-id`, or nil. `dashboard-id` may be nil (e.g. a legacy Pulse with no Dashboard), in
  which case the result is nil."
  [dashboard-id :- [:maybe ::lib.schema.id/dashboard]]
  (t2/select-one :model/Dashboard :id dashboard-id))

(mu/defn dashboard-archived? :- :boolean
  "Whether the Dashboard with `dashboard-id` exists and is archived."
  [dashboard-id :- [:maybe ::lib.schema.id/dashboard]]
  (t2/exists? :model/Dashboard :id dashboard-id :archived true))

(mu/defn dashboard-collection-id
  "The Collection id of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one-fn :collection_id :model/Dashboard, :id dashboard-id))

(mu/defn dashboards-by-id
  "The `:id`, `:name` and `:collection_id` of the Dashboards with `dashboard-ids`."
  [dashboard-ids :- [:sequential {:min 1} ::lib.schema.id/dashboard]]
  (app-db/select-batched #(t2/select [:model/Dashboard :id :name :collection_id] :id [:in %]) dashboard-ids))

(mu/defn subscriptions-for-dashboards
  "The `:dashboard-id`, `:pulse-id`, `:name` and `:collection-id` of each Pulse (subscription) attached to one of the
  Dashboards with `dashboard-ids`, with the `:card-id` of each of its PulseCards, nil for a Pulse that has none."
  [dashboard-ids :- [:sequential {:min 1} ::lib.schema.id/dashboard]]
  (app-db/select-batched #(app-db/query {:select-distinct [[:p.dashboard_id :dashboard-id] [:p.id :pulse-id] [:p.name :name]
                                                           [:p.collection_id :collection-id] [:pc.card_id :card-id]]
                                         :from            [[(t2/table-name :model/Pulse) :p]]
                                         :left-join       [[(t2/table-name :model/PulseCard) :pc] [:= :p.id :pc.pulse_id]]
                                         :where           [:in :p.dashboard_id %]})
                         dashboard-ids))

(mu/defn dashcards-with-cards-for-dashboards
  "The `:id`, `:dashboard_id` and `:card_id` of the DashboardCards showing a Card on the Dashboards with
  `dashboard-ids`, in id order."
  [dashboard-ids :- [:sequential {:min 1} ::lib.schema.id/dashboard]]
  (vec (sort-by :id (app-db/select-batched #(app-db/query {:select [:dc.id :dc.dashboard_id :dc.card_id]
                                                           :from   [[(t2/table-name :model/DashboardCard) :dc]]
                                                           :where  [:and
                                                                    [:in :dc.dashboard_id %]
                                                                    [:not= :dc.card_id nil]]})
                                           dashboard-ids))))

(mu/defn channel
  "The Channel with `channel-id`, or nil."
  [channel-id :- ms/PositiveInt]
  (t2/select-one :model/Channel :id channel-id))

(mu/defn active-http-channel-exists?
  "Whether an active HTTP Channel exists."
  []
  (t2/exists? :model/Channel :type :channel/http :active true))

(mu/defn superusers
  "The superusers."
  []
  (t2/select :model/User :is_superuser true))

(mu/defn user-emails-by-id
  "A map of User id to email for the Users with `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (app-db/select-batched-map #(t2/select-pk->fn :email :model/User, :id [:in %]) user-ids))

(mu/defn pulse
  "The Pulse with `pulse-id`, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select-one :model/Pulse :id pulse-id))

(mu/defn pulses-by-ids
  "A map from id to the Pulse for each of `pulse-ids` that exists, archived or not."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]]
  (app-db/select-batched-map #(t2/select-pk->fn identity :model/Pulse :id [:in %]) pulse-ids))

(mu/defn pulses-for-dashboards
  "The Pulses (subscriptions) of the Dashboards with `dashboard-ids`."
  [dashboard-ids :- [:sequential {:min 1} ::lib.schema.id/dashboard]]
  (app-db/select-batched #(t2/select :model/Pulse :dashboard_id [:in %]) dashboard-ids))

(mu/defn pulse-id
  "The id of the Pulse with `pulse-id` if it exists, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select-one-pk :model/Pulse :id pulse-id))

(mu/defn pulse-id-of-channel
  "The id of the Pulse of the PulseChannel with `pulse-channel-id`, or nil."
  [pulse-channel-id :- ms/PositiveInt]
  (t2/select-one-fn :pulse_id :model/PulseChannel :id pulse-channel-id))

(mu/defn unarchived-pulse
  "The unarchived Pulse with `pulse-id`, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select-one :model/Pulse :id pulse-id :archived false))

(mu/defn unarchived-non-alert-pulse
  "The unarchived, non-alert Pulse with `pulse-id`, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select-one :model/Pulse :id pulse-id :archived false :alert_condition nil))

(mu/defn alert
  "The Pulse with `pulse-id` if it is an alert, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select-one :model/Pulse, :id pulse-id, :alert_condition [:not= nil]))

(mu/defn alerts
  "The alert-type Pulses (unarchived unless `archived?`), optionally narrowed to those with a recipient or creator
  `user-id`, ordered by lower-cased name."
  [archived? :- :boolean
   user-id   :- [:maybe ::lib.schema.id/user]]
  (t2/select :model/Pulse
             (merge {:select-distinct [:p.* [[:lower :p.name] :lower-name]]
                     :from            [[(t2/table-name :model/Pulse) :p]]
                     :where           [:and
                                       [:not= :p.alert_condition nil]
                                       [:= :p.archived archived?]
                                       (when user-id
                                         [:or
                                          [:= :p.creator_id user-id]
                                          [:= :pcr.user_id user-id]])]
                     :order-by        [[:lower-name :asc]]}
                    (when user-id
                      {:left-join [[(t2/table-name :model/PulseChannel) :pchan] [:= :p.id :pchan.pulse_id]
                                   [(t2/table-name :model/PulseChannelRecipient) :pcr] [:= :pchan.id :pcr.pulse_channel_id]]}))))

(mu/defn pulses
  "The dashboard-subscription Pulses (unarchived unless `archived?`), optionally narrowed to `dashboard-id` and/or
  those with a recipient or creator `user-id`, ordered by lower-cased name. With `dashboard-name?`, each Pulse also has
  the `:dashboard_name` of its Dashboard, nil when it has none."
  [archived?       :- :boolean
   dashboard-id    :- [:maybe ::lib.schema.id/dashboard]
   user-id         :- [:maybe ::lib.schema.id/user]
   dashboard-name? :- :boolean]
  (t2/select :model/Pulse
             {:select-distinct (cond-> [:p.* [[:lower :p.name] :lower-name]]
                                 dashboard-name? (conj [:d.name :dashboard_name]))
              :from            [[(t2/table-name :model/Pulse) :p]]
              :left-join       (into
                                [[(t2/table-name :model/Dashboard) :d] [:= :p.dashboard_id :d.id]]
                                (when user-id
                                  [[(t2/table-name :model/PulseChannel) :pchan]         [:= :p.id :pchan.pulse_id]
                                   [(t2/table-name :model/PulseChannelRecipient) :pcr] [:= :pchan.id :pcr.pulse_channel_id]]))
              :where           [:and
                                [:= :p.alert_condition nil]
                                [:= :p.archived archived?]
                                [:or
                                 [:= :p.dashboard_id nil]
                                 [:= :d.archived false]]
                                (when dashboard-id
                                  [:= :p.dashboard_id dashboard-id])
                                (when user-id
                                  [:and
                                   [:not= :p.dashboard_id nil]
                                   [:or
                                    [:= :p.creator_id user-id]
                                    [:= :pcr.user_id user-id]]])]
              :order-by        [[:lower-name :asc]]}))

(mu/defn alerts-for-card-and-user
  "The alert-type Pulses (unarchived unless `archived?`) on the Card with `card-id` that the User with `user-id` is
  set to receive."
  [card-id   :- ::lib.schema.id/card
   user-id   :- ::lib.schema.id/user
   archived? :- :boolean]
  (t2/select :model/Pulse
             {:select [:p.*]
              :from   [[(t2/table-name :model/Pulse) :p]]
              :join   [[(t2/table-name :model/PulseCard) :pc] [:= :p.id :pc.pulse_id]
                       [(t2/table-name :model/PulseChannel) :pchan] [:= :pchan.pulse_id :p.id]
                       [(t2/table-name :model/PulseChannelRecipient) :pcr] [:= :pchan.id :pcr.pulse_channel_id]]
              :where  [:and
                       [:not= :p.alert_condition nil]
                       [:= :pc.card_id card-id]
                       [:= :pcr.user_id user-id]
                       [:= :p.archived archived?]]}))

(mu/defn alerts-for-cards
  "The alert-type Pulses (unarchived unless `archived?`) on any of the Cards with `card-ids`."
  [card-ids  :- [:sequential ::lib.schema.id/card]
   archived? :- :boolean]
  (app-db/select-batched #(t2/select :model/Pulse
                                     {:select [:p.*]
                                      :from   [[(t2/table-name :model/Pulse) :p]]
                                      :join   [[(t2/table-name :model/PulseCard) :pc] [:= :p.id :pc.pulse_id]]
                                      :where  [:and
                                               [:not= :p.alert_condition nil]
                                               [:in :pc.card_id %]
                                               [:= :p.archived archived?]]})
                         card-ids))

(mu/defn legacy-pulse-count
  "The number of unarchived Pulses that are neither dashboard subscriptions nor alerts."
  []
  (t2/count :model/Pulse :dashboard_id nil :alert_condition nil :archived false))

(mu/defn legacy-pulses
  "The unarchived Pulses that are neither dashboard subscriptions nor alerts."
  []
  (t2/select :model/Pulse :dashboard_id nil :alert_condition nil :archived false))

(mu/defn insert-pulses!
  "Insert the Pulse `pulses` with one statement per distinct set of columns and return the inserted instances in their
  order."
  [pulses :- [:sequential {:min 1} (mut/dissoc ::pulse.schema/pulse.update :id)]]
  (app-db/insert-returning-instances! :model/Pulse pulses))

(mu/defn dashboard-collection-clause
  "The HoneySQL expression for the Collection of the Dashboard with `dashboard-id`, which the Pulse that subscribes to
  the Dashboard is in."
  [dashboard-id :- ::lib.schema.id/dashboard]
  ^:allow-subquery {:select [:d.collection_id]
                    :from   [[(t2/table-name :model/Dashboard) :d]]
                    :where  [:= :d.id dashboard-id]})

(mu/defn update-pulse!
  "Apply `changes` to the Pulse with `pulse-id`."
  [pulse-id :- ::lib.schema.id/pulse
   changes  :- (mut/dissoc ::pulse.schema/pulse.update :id)]
  (t2/update! :model/Pulse :id pulse-id changes))

(mu/defn update-pulses!
  "Apply to the Pulse rows their changes in `updates`, each the `:id` of a row and the columns to change."
  [updates :- [:sequential ::pulse.schema/pulse.update]]
  (app-db/update-grouped! :model/Pulse updates))

(mu/defn update-pulses-for-dashboards!
  "Apply the changes of each Dashboard in `changes-by-dashboard`, a map of Dashboard id to changes with the same keys,
  to the Pulses of that Dashboard in one statement per partition of Dashboards, leaving `updated_at` untouched."
  [changes-by-dashboard :- [:map-of {:min 1} ::lib.schema.id/dashboard (mut/dissoc ::pulse.schema/pulse.update :id)]]
  (let [columns  (vec (distinct (mapcat keys (vals changes-by-dashboard))))
        value-of (fn [changes-of-chunk column]
                   (into [:case]
                         (concat (mapcat (fn [[dashboard-id changes]]
                                           [[:= :dashboard_id dashboard-id] (get changes column)])
                                         changes-of-chunk)
                                 [:else column])))]
    (app-db/sum-batched app-db/update-partition-size (fn [dashboard-ids]
                                                       (let [changes-of-chunk (select-keys changes-by-dashboard dashboard-ids)]
                                                         (t2/update! :model/Pulse
                                                                     :dashboard_id [:in (vec dashboard-ids)]
                                                                     (-> (into {} (map (juxt identity #(value-of changes-of-chunk %))) columns)
                                                                         (assoc :updated_at :updated_at))))) (keys changes-by-dashboard))))

(mu/defn pulse-cards-for-pulses
  "The non-archived Cards of the Pulses with `pulse-ids` together with their PulseCard options, in position order."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]]
  (app-db/select-batched
   #(t2/select
     :model/Card
     {:select    [:c.id :c.name :c.description :c.collection_id :c.display :pc.include_csv :pc.include_xls :pc.format_rows :pc.pivot_results
                  :pc.dashboard_card_id :dc.dashboard_id [nil :parameter_mappings] [:p.id :pulse_id]] ;; :dc.parameter_mappings - how do you select this?
      :from      [[(t2/table-name :model/Pulse) :p]]
      :join      [[(t2/table-name :model/PulseCard) :pc] [:= :p.id :pc.pulse_id]
                  [(t2/table-name :model/Card) :c] [:= :c.id :pc.card_id]]
      :left-join [[(t2/table-name :model/DashboardCard) :dc] [:= :pc.dashboard_card_id :dc.id]]
      :where     [:and
                  [:in :p.id %]
                  [:= :c.archived false]]
      :order-by [[:pc.position :asc]]})
   pulse-ids))

(mu/defn pulse-card-refs-for-pulses
  "The Pulse id, the Card id (as `:id`), export options, and DashboardCard id of the PulseCards of the Pulses with
  `pulse-ids`, in position order."
  [pulse-ids :- [:sequential {:min 1} ::lib.schema.id/pulse]]
  (app-db/select-batched #(t2/select [:model/PulseCard :pulse_id [:card_id :id] :include_csv :include_xls :dashboard_card_id]
                                     :pulse_id [:in %]
                                     {:order-by [[:position :asc]]})
                         pulse-ids))

(mu/defn max-pulse-card-positions
  "A map of Pulse id to the largest position of its PulseCards, for the Pulses among `pulse-ids` that have any."
  [pulse-ids :- [:sequential {:min 1} ::lib.schema.id/pulse]]
  (into {}
        (map (juxt :pulse_id :max))
        (app-db/select-batched #(app-db/query {:select   [:pulse_id [[:max :position] :max]]
                                               :from     [(t2/table-name :model/PulseCard)]
                                               :where    [:in :pulse_id %]
                                               :group-by [:pulse_id]})
                               pulse-ids)))

(mu/defn next-pulse-card-position-clause
  "The HoneySQL expression for the position after the last PulseCard of the Pulse with `pulse-id`, 0 for the first,
  reading the largest position through a derived table, which MySQL requires of a read of the table a statement
  writes."
  [pulse-id :- ::lib.schema.id/pulse]
  [:+
   [:coalesce
    ^:allow-subquery {:select [:last.position]
                      :from   [[^:allow-subquery {:select [[[:max :pc.position] :position]]
                                                  :from   [[(t2/table-name :model/PulseCard) :pc]]
                                                  :where  [:= :pc.pulse_id pulse-id]}
                                :last]]}
    [:inline -1]]
   [:inline 1]])

(mu/defn insert-pulse-cards!
  "Insert the PulseCard `rows`, returning the inserted instances."
  [rows :- [:sequential (mut/dissoc ::pulse.schema/pulse-card.update :id)]]
  (u/prog1 (app-db/insert-returning-instances! :model/PulseCard rows)
    (change-log/log-changes! :model/PulseCard :insert <>)))

(mu/defn pulse-cards-for-dashcards
  "The PulseCards of the DashboardCards with `dashcard-ids`."
  [dashcard-ids :- [:sequential ::lib.schema.id/dashcard]]
  (app-db/select-batched #(t2/select :model/PulseCard :dashboard_card_id [:in %]) dashcard-ids))

(mu/defn pulse-card-ids-for-dashcards :- [:sequential ms/PositiveInt]
  "The ids of the PulseCards of the DashboardCards with `dashcard-ids`."
  [dashcard-ids :- [:sequential ::lib.schema.id/dashcard]]
  (app-db/select-batched #(t2/select-pks-vec :model/PulseCard :dashboard_card_id [:in %]) dashcard-ids))

(mu/defn pulse-card-ids-for-pulses :- [:sequential ms/PositiveInt]
  "The ids of the PulseCards of the Pulses with `pulse-ids`."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]]
  (app-db/select-batched #(t2/select-pks-vec :model/PulseCard :pulse_id [:in %]) pulse-ids))

(mu/defn delete-pulse-cards!
  "Delete the PulseCards with `ids`, returning the number deleted."
  [ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size (fn [chunk]
                                                     (change-log/log-rows! :model/PulseCard :delete :id [:in (vec chunk)])
                                                     (t2/delete! :model/PulseCard :id [:in (vec chunk)])) ids))

(mu/defn pulse-channels-for-pulse
  "The PulseChannels of the Pulse with `pulse-id`."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select :model/PulseChannel :pulse_id pulse-id))

(mu/defn pulse-channels-for-pulses
  "The PulseChannels of the Pulses with `pulse-ids`."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]]
  (app-db/select-batched #(t2/select :model/PulseChannel :pulse_id [:in %]) pulse-ids))

(mu/defn email-pulse-channel
  "The email PulseChannel of the Pulse with `pulse-id`, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (when-not (pos-int? pulse-id)
    (throw (ex-info "pulse-id must be a positive integer" {:pulse-id pulse-id})))
  (t2/select-one :model/PulseChannel :pulse_id pulse-id :channel_type "email"))

(mu/defn email-pulse-channel-id
  "The id of the email PulseChannel of the Pulse with `pulse-id`, or nil."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select-one-pk :model/PulseChannel :pulse_id pulse-id :channel_type "email"))

(mu/defn pulse-ids-with-channels
  "The set of ids among `pulse-ids` of the Pulses that still have a PulseChannel."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]]
  (app-db/select-batched-set #(t2/select-fn-set :pulse_id :model/PulseChannel :pulse_id [:in %]) pulse-ids))

(mu/defn pulse-channel-details-by-ids
  "A map of PulseChannel id to its `:details`, for the PulseChannels with `channel-ids`."
  [channel-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/select-batched-map #(t2/select-pk->fn :details :model/PulseChannel :id [:in %]) channel-ids))

(mu/defn pulse-channels-without-recipients
  "The id, details, Channel, and type of the PulseChannels of the Pulse with `pulse-id` that have no recipients."
  [pulse-id :- ::lib.schema.id/pulse]
  (t2/select [:model/PulseChannel :id :details :channel_id :channel_type]
             {:where [:and
                      [:= :pulse_id pulse-id]
                      [:not [:exists ^:allow-subquery
                             {:select [1]
                              :from   [(t2/table-name :model/PulseChannelRecipient)]
                              :where  [:= (u/qualified-key (t2/table-name :model/PulseChannelRecipient) :pulse_channel_id)
                                       (u/qualified-key (t2/table-name :model/PulseChannel) :id)]}]]]}))

(mu/defn enabled-pulse-channel-ids
  "The ids among `channel-ids` of enabled PulseChannels, or nil."
  [channel-ids :- [:set ms/PositiveInt]]
  (app-db/select-batched-set #(t2/select-pks-set :model/PulseChannel :id [:in %] :enabled true) channel-ids))

(mu/defn active-dashboard-subscription-channels
  "The enabled PulseChannels of dashboard subscriptions whose Dashboard is not archived."
  []
  (t2/select :model/PulseChannel
             {:select    [:pc.*]
              :from      [[(t2/table-name :model/PulseChannel) :pc]]
              :left-join [[(t2/table-name :model/Pulse) :p] [:= :pc.pulse_id :p.id]
                          [(t2/table-name :model/Dashboard) :d] [:= :p.dashboard_id :d.id]]
              :where     [:and
                          [:= :pc.enabled true]
                          ;; only do this for dashboard subscriptions, alert has been
                          ;; migrated to notifications
                          [:not= :p.dashboard_id nil]
                          [:= :d.archived false]]}))

(mu/defn insert-pulse-channels! :- [:sequential ::pulse.schema/pulse-channel]
  "Insert the PulseChannel `rows` in one statement and return the inserted instances in their order."
  [rows :- [:sequential (mut/dissoc ::pulse.schema/pulse-channel.update :id)]]
  (u/prog1 (app-db/insert-returning-instances! :model/PulseChannel rows)
    (change-log/log-changes! :model/PulseChannel :insert <>)))

(mu/defn update-pulse-channels!
  "Apply `changes` to the PulseChannels with `channel-ids`."
  [channel-ids :- [:sequential {:min 1} ms/PositiveInt]
   changes     :- (mut/dissoc ::pulse.schema/pulse-channel.update :id)]
  (app-db/sum-batched app-db/update-partition-size (fn [chunk]
                                                     (change-log/log-rows! :model/PulseChannel :update :id [:in (vec chunk)])
                                                     (t2/update! :model/PulseChannel :id [:in (vec chunk)] changes)) channel-ids))

(mu/defn set-pulse-channels-enabled!
  "Set the enabled flag of the PulseChannels of the Pulses with `pulse-ids` that have the other one."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]
   enabled?  :- :boolean]
  (app-db/sum-batched app-db/update-partition-size (fn [chunk]
                                                     (change-log/log-rows! :model/PulseChannel :update :pulse_id [:in (vec chunk)] :enabled (not enabled?))
                                                     (t2/update! :model/PulseChannel :pulse_id [:in (vec chunk)] :enabled (not enabled?) {:enabled enabled?})) pulse-ids))

(mu/defn pulse-channel
  "The PulseChannel with `channel-id`, or nil."
  [channel-id :- ms/PositiveInt]
  (t2/select-one :model/PulseChannel :id channel-id))

(mu/defn pulse-channels-with-ids
  "The PulseChannels with `channel-ids`."
  [channel-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/PulseChannel :id [:in %]) channel-ids))

(mu/defn delete-pulse-channels!
  "Delete the PulseChannels with `channel-ids` and, with them, their PulseChannelRecipients."
  [channel-ids :- [:sequential ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size (fn [chunk]
                                                     (change-log/log-rows! :model/PulseChannelRecipient :delete :pulse_channel_id [:in (vec chunk)])
                                                     (change-log/log-rows! :model/PulseChannel :delete :id [:in (vec chunk)])
                                                     (t2/delete! :model/PulseChannel :id [:in (vec chunk)])) channel-ids))

(mu/defn active-recipients-for-channels
  "The id, email, name, and PulseChannel id of the active User recipients of the PulseChannels with `channel-ids`, in
  User id order."
  [channel-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by :id (app-db/select-batched #(t2/select [:model/User :id :email :first_name :last_name :pcr.pulse_channel_id]
                                                       {:left-join [[(t2/table-name :model/PulseChannelRecipient) :pcr] [:= (u/qualified-key (t2/table-name :model/User) :id) :pcr.user_id]]
                                                        :where     [:and
                                                                    [:in :pcr.pulse_channel_id %]
                                                                    [:= (u/qualified-key (t2/table-name :model/User) :is_active) true]]})
                                           channel-ids))))

(mu/defn pulse-channel-recipient-id
  "The id of the PulseChannelRecipient of the User with `user-id` on the PulseChannel with `channel-id`, or nil."
  [channel-id :- ms/PositiveInt
   user-id    :- ::lib.schema.id/user]
  (t2/select-one-pk :model/PulseChannelRecipient :pulse_channel_id channel-id :user_id user-id))

(mu/defn pulse-channel-recipients-for-channels
  "The PulseChannelRecipients of the PulseChannels with `channel-ids`."
  [channel-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/PulseChannelRecipient :pulse_channel_id [:in %]) channel-ids))

(mu/defn pulse-channel-recipients-for-users
  "The PulseChannelRecipients of the Users with `user-ids`."
  [user-ids :- [:sequential ::lib.schema.id/user]]
  (app-db/select-batched #(t2/select :model/PulseChannelRecipient :user_id [:in %]) user-ids))

(mu/defn pulse-channel-recipients-by-ids
  "The PulseChannelRecipients with `recipient-ids`."
  [recipient-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/PulseChannelRecipient :id [:in %]) recipient-ids))

(mu/defn pulse-channel-recipient-counts
  "A map of PulseChannel id to its number of PulseChannelRecipients, for the PulseChannels with `channel-ids`."
  [channel-ids :- [:sequential ms/PositiveInt]]
  (into {}
        (map (juxt :pulse_channel_id :count))
        (app-db/select-batched #(t2/select [:model/PulseChannelRecipient :pulse_channel_id [[:count :*] :count]]
                                           :pulse_channel_id [:in %]
                                           {:group-by [:pulse_channel_id]})
                               channel-ids)))

(mu/defn insert-pulse-channel-recipients!
  "Insert the PulseChannelRecipient `rows`, returning the inserted instances."
  [rows :- [:sequential (mut/dissoc ::pulse.schema/pulse-channel-recipient.update :id)]]
  (u/prog1 (app-db/insert-returning-instances! :model/PulseChannelRecipient rows)
    (change-log/log-changes! :model/PulseChannelRecipient :insert <>)))

(mu/defn delete-pulse-channel-recipients!
  "Delete the PulseChannelRecipients with `recipient-ids`."
  [recipient-ids :- [:sequential ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size (fn [chunk]
                                                     (change-log/log-rows! :model/PulseChannelRecipient :delete :id [:in (vec chunk)])
                                                     (t2/delete! :model/PulseChannelRecipient :id [:in (vec chunk)])) recipient-ids))

(mu/defn delete-pulse-channel-recipients-raw!
  "Delete the PulseChannelRecipients with `recipient-ids`, without running model hooks."
  [recipient-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (t2/with-transaction [_conn]
    (app-db/sum-batched app-db/delete-partition-size (fn [chunk]
                                                       (change-log/log-rows! :model/PulseChannelRecipient :delete :id [:in (vec chunk)])
                                                       #_{:clj-kondo/ignore [:metabase/change-log-raw-write]} ; logged on the line above
                                                       (t2/delete! (t2/table-name :model/PulseChannelRecipient) :id [:in (vec chunk)])) recipient-ids)))

(mu/defn user-tenant-ids
  "A map of User ID to `:tenant_id` for `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (app-db/select-batched-map #(t2/select-pk->fn :tenant_id :model/User :id [:in %]) user-ids))

(mu/defn users-names-and-emails-by-id
  "The first name, last name, and email of the Users with `user-ids`, by User id."
  [user-ids :- [:sequential ::lib.schema.id/user]]
  (app-db/select-batched-map #(t2/select-pk->fn (fn [user] (dissoc user :id)) [:model/User :id :first_name :last_name :email] :id [:in %])
                             user-ids))

(mu/defn pulses-with-ids
  "The Pulses whose ids are in `pulse-ids`, archived or not."
  [pulse-ids :- [:sequential ::lib.schema.id/pulse]]
  (app-db/select-batched #(t2/select :model/Pulse :id [:in %]) pulse-ids))

(mu/defn dashboard-parameters
  "The id and parameters of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one [:model/Dashboard :id :parameters] :id dashboard-id))

(mu/defn dashboard-name-description-creator
  "The name, description, and creator id of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one [:model/Dashboard :name :description :creator_id] :id dashboard-id))

(mu/defn unarchived-pulses-for-dashboard
  "The unarchived Pulses of the Dashboard with `dashboard-id`, in id order."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select :model/Pulse :dashboard_id dashboard-id :archived false {:order-by [[:id :asc]]}))

(mu/defn collection-pulse-items :- [:maybe :map]
  "The query of the Pulses, but the alerts and the dashboard subscriptions, in `collection` that the collection items
  listing of `opts` holds, nil when `opts` restrict the items to
  those created by a user, which Pulses do not record."
  [collection                                        :- :map
   {:keys [archived? pinned-state created-by-id]} :- :map]
  (when (nil? created-by-id)
    {:select-distinct [:p.id
                       :p.name
                       :p.entity_id
                       :p.collection_position
                       :p.collection_id
                       [[:literal "pulse"] :model]]
     :from            [[(t2/table-name :model/Pulse) :p]]
     :left-join       [[(t2/table-name :model/PulseCard) :pc] [:= :p.id :pc.pulse_id]]
     :where           [:and
                       [:= :p.collection_id      (:id collection)]
                       [:= :p.archived           (boolean archived?)]
                       [:= :p.alert_condition    nil]
                       [:= :p.dashboard_id nil]
                       (collections.listing/pinned-state->clause pinned-state :p.collection_position)]}))

(mu/defn pulse-channel-ids-for-channels
  "The IDs of the PulseChannels of the Channels with `channel-ids`."
  [channel-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select-pks-vec :model/PulseChannel :channel_id [:in %]) channel-ids))

(mu/defn dashboard-subscription-count-for-channel :- ms/IntGreaterThanOrEqualToZero
  "The number of dashboard subscriptions with an enabled PulseChannel that sends to the Channel with `channel-id`:
  unarchived Pulses without an alert condition whose Dashboard is not archived."
  [channel-id :- ms/PositiveInt]
  (t2/count :model/Pulse {:from      [[(t2/table-name :model/Pulse) :p]]
                          :left-join [[(t2/table-name :model/Dashboard) :d] [:= :p.dashboard_id :d.id]]
                          ;; the migration to notifications left the Pulses of legacy alerts unarchived
                          :where     [:and
                                      [:= :p.alert_condition nil]
                                      [:= :p.archived false]
                                      [:or [:= :p.dashboard_id nil] [:= :d.archived false]]
                                      ;; not a join, which counts a Pulse once per PulseChannel on the Channel
                                      [:in :p.id ^:allow-subquery {:select [:pulse_id]
                                                                   :from   [(t2/table-name :model/PulseChannel)]
                                                                   :where  [:and
                                                                            [:= :channel_id channel-id]
                                                                            [:= :enabled true]]}]]}))

(mu/defn positioned-pulses-in-collections :- [:sequential [:map {:closed true}
                                                           [:id                  ms/PositiveInt]
                                                           [:collection_id       [:maybe ms/PositiveInt]]
                                                           [:collection_position ms/PositiveInt]]]
  "The `:id`, `:collection_id` and `:collection_position` of the Pulses that have a position in the Collections with
  `collection-ids`, nil for the root."
  [collection-ids :- [:sequential [:maybe ::lib.schema.id/collection]]]
  (let [select-positioned #(t2/select [:model/Pulse :id :collection_id :collection_position]
                                      {:where [:and [:not= :collection_position nil] (collection/collection-ids-clause %)]})]
    (if (seq collection-ids)
      (app-db/select-batched select-positioned collection-ids)
      (select-positioned []))))
