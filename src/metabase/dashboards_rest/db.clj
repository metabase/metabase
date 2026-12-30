(ns ^{:instrument/args true} metabase.dashboards-rest.db
  "Application database queries for the dashboards REST module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn dashboards
  "The archived or unarchived (`archived?`) Dashboards, restricted to those created by `creator-id` when given, in
  case-insensitive name order."
  [archived?  :- :boolean
   creator-id :- [:maybe ::lib.schema.id/user]]
  (t2/select :model/Dashboard {:where    [:and
                                          (when creator-id [:= :creator_id creator-id])
                                          [:= :archived archived?]]
                               :order-by [[[:lower :name]]]}))

(mu/defn dashboard
  "The Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one :model/Dashboard :id dashboard-id))

(mu/defn dashboard-public-uuid
  "The public uuid of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one-fn :public_uuid :model/Dashboard :id dashboard-id))

(mu/defn public-dashboards
  "The name, id, and public uuid of the unarchived Dashboards that are publicly shared."
  []
  (t2/select [:model/Dashboard :name :id :public_uuid], :public_uuid [:not= nil], :archived false))

(mu/defn embeddable-dashboards
  "The name and id of the unarchived Dashboards with embedding enabled."
  []
  (t2/select [:model/Dashboard :name :id], :enable_embedding true, :archived false))

(mu/defn dashboard-item-cards
  "The card items of the Dashboard with `dashboard-id`, for the `/:id/items` endpoint: id, name, description, entity
  id, collection position, display, last-used-at, collection id, archived flags, database id, the query columns that
  decide `:based_on_upload`, and moderated status. Paged by `limit`/`offset` when `paged?`."
  [dashboard-id :- ::lib.schema.id/dashboard
   paged?       :- :boolean
   limit        :- [:maybe ms/PositiveInt]
   offset       :- [:maybe ms/IntGreaterThanOrEqualToZero]]
  (app-db/query
   (cond-> {:select [:c.id :c.name :c.description :c.entity_id :c.collection_position :c.display
                     :c.last_used_at :c.collection_id :c.archived_directly :c.archived :c.database_id
                     :c.dashboard_id :c.dataset_query :c.table_id :c.query_type :t.is_upload
                     [nil :location]
                     [[:literal "card"] :model]
                     [^:allow-subquery {:select   [:status]
                                        :from     [(t2/table-name :model/ModerationReview)]
                                        :where    [:and
                                                   [:= :moderated_item_type "card"]
                                                   [:= :moderated_item_id :c.id]
                                                   [:= :most_recent true]]
                                        ;; limit 1 to ensure that there is only one result but this invariant should
                                        ;; hold true, just protecting against potential bugs
                                        :order-by [[:id :desc]]
                                        :limit    1}
                      :moderated_status]]
            :from      [[(t2/table-name :model/Card) :c]]
            :left-join [[(t2/table-name :model/Table) :t] [:= :t.id :c.table_id]]
            :where     [:and
                        [:= :c.dashboard_id dashboard-id]
                        [:exists ^:allow-subquery {:select 1
                                                   :from   [[(t2/table-name :model/DashboardCard) :dc]]
                                                   :where  [:and [:= :c.id :dc.card_id] [:= :c.dashboard_id :dc.dashboard_id]]}]
                        [:= :c.archived false]]}
     paged? (merge {:limit limit :offset offset}))))

(mu/defn query-average-execution-times
  "A map of query hash to average execution time for the Queries with `query-hashes`."
  [query-hashes :- [:sequential bytes?]]
  (app-db/select-batched-map #(t2/select-fn->fn :query_hash :average_execution_time :model/Query :query_hash [:in %]) query-hashes))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn fields-by-ids
  "The Fields with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/Field :id [:in %]) ids))

(mu/defn card-queries
  "A map of the id of each Card with `card-ids` to its query."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched-map #(t2/select-pk->fn :dataset_query :model/Card :id [:in %]) card-ids))

(mu/defn collection
  "The Collection with `collection-id`, or nil."
  [collection-id :- [:maybe ::lib.schema.id/collection]]
  (t2/select-one :model/Collection :id collection-id))

(mu/defn personal-collection-for-user
  "The personal Collection of the User with `user-id`, or nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one :model/Collection :personal_owner_id user-id))

(mu/defn dashcard
  "The DashboardCard with `dashcard-id`, or nil."
  [dashcard-id :- ::lib.schema.id/dashcard]
  (t2/select-one :model/DashboardCard :id dashcard-id))

(mu/defn dashcard-in-dashboard
  "The DashboardCard with `dashcard-id` on the Dashboard with `dashboard-id`, or nil."
  [dashcard-id  :- ::lib.schema.id/dashcard
   dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one :model/DashboardCard :id dashcard-id :dashboard_id dashboard-id))
