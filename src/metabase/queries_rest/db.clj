(ns metabase.queries-rest.db
  "Application database queries for the queries REST module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn- cards-by-name-query :- :map
  "The query part that puts Cards in case-insensitive name order, and keeps only those of `card-type` (when given)."
  [card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (cond-> {:order-by [[[:lower :name] :asc]]}
    card-type (sql.helpers/where [:= :type (name card-type)])))

(mu/defn unarchived-cards
  "The unarchived Cards of `card-type` (when given), in case-insensitive name order."
  [card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card, :archived false, (cards-by-name-query card-type)))

(mu/defn unarchived-cards-by-creator
  "The unarchived Cards created by the User with `creator-id`, of `card-type` (when given), in case-insensitive
  name order."
  [creator-id :- ::lib.schema.id/user
   card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card, :creator_id creator-id, :archived false, (cards-by-name-query card-type)))

(mu/defn unarchived-cards-for-database
  "The unarchived Cards of the Database with `database-id`, of `card-type` (when given), in case-insensitive
  name order."
  [database-id :- ::lib.schema.id/database
   card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card, :database_id database-id, :archived false, (cards-by-name-query card-type)))

(mu/defn unarchived-cards-for-table
  "The unarchived Cards of the Table with `table-id`, of `card-type` (when given), in case-insensitive
  name order."
  [table-id :- ::lib.schema.id/table
   card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card, :table_id table-id, :archived false, (cards-by-name-query card-type)))

(mu/defn archived-cards
  "The archived Cards of `card-type` (when given), in case-insensitive name order."
  [card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card, :archived true, (cards-by-name-query card-type)))

(mu/defn cards-with-query-like
  "The Cards whose query matches the SQL LIKE `pattern`, of `card-type` (when given), in case-insensitive name order."
  [pattern :- :string
   card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card {:where    [:and
                                     [:like :dataset_query pattern]
                                     (when card-type [:= :type (name card-type)])]
                          :order-by [[[:lower :name] :asc]]}))

(mu/defn card-bookmarks-for-user
  "The Card ids bookmarked by the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (t2/select [:model/CardBookmark :card_id] :user_id user-id))

(mu/defn cards-using-model
  "The unarchived Cards of the same Database as the model Card with `model-id` whose query mentions it, of
  `card-type` (when given), in case-insensitive name order."
  [model-id :- ms/PositiveInt
   card-type :- [:maybe ::lib.schema.metadata/card.type]]
  (t2/select :model/Card {:select [:c.*]
                          :from [[(t2/table-name :model/Card) :m]]
                          :join [[(t2/table-name :model/Card) :c] [:and
                                                                   [:= :c.database_id :m.database_id]
                                                                   [:or
                                                                    [:like :c.dataset_query (format "%%card__%s%%" model-id)]
                                                                    [:like :c.dataset_query (format "%%#%s%%" model-id)]]]]
                          :where [:and
                                  [:= :m.id model-id]
                                  [:not :c.archived]
                                  (when card-type [:= :c.type (name card-type)])]
                          :order-by [[[:lower :c.name] :asc]]}))

(mu/defn public-cards
  "The name, id, and public uuid of the unarchived Cards that are publicly shared."
  []
  (t2/select [:model/Card :name :id :public_uuid], :public_uuid [:not= nil], :archived false))

(mu/defn embeddable-cards
  "The name and id of the unarchived Cards with embedding enabled."
  []
  (t2/select [:model/Card :name :id], :enable_embedding true, :archived false))

(mu/defn segment-database-id
  "The Database id of the Table of the Segment with `segment-id`, or nil."
  [segment-id :- ::lib.schema.id/segment]
  (t2/select-one-fn :db_id :model/Table {:select [:t.db_id]
                                         :from [[(t2/table-name :model/Table) :t]]
                                         :join [[(t2/table-name :model/Segment) :m] [:= :t.id :m.table_id]]
                                         :where [:= :m.id segment-id]}))

(mu/defn table-database-id
  "The Database id of the Table with `table-id`, or nil."
  [table-id :- ::lib.schema.id/table]
  (t2/select-one-fn :db_id :model/Table, :id table-id))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn cards-by-id
  "A map of Card id to Card for the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (mdb/select-batched-map #(t2/select-fn->fn :id identity :model/Card :id [:in %]) card-ids))

(mu/defn card-query
  "The query of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one-fn :dataset_query :model/Card :id card-id))

(mu/defn card-public-uuid-columns
  "The public uuid of the Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one [:model/Card :public_uuid] :id card-id))

(mu/defn compatible-series-cards
  "The unarchived Cards other than `excluded-card-id` displayed as one of `display-types`, newest first, whose id is
  less than `last-cursor` (when given), excluding `exclude-ids`, and whose lower-cased name matches the SQL LIKE
  `name-pattern` (when given). Up to `limit` results (when given)."
  [excluded-card-id :- ::lib.schema.id/card
   display-types :- [:set :keyword]
   last-cursor :- [:maybe ms/PositiveInt]
   exclude-ids :- [:maybe [:sequential ms/PositiveInt]]
   name-pattern :- [:maybe [:or :string vector?]]
   limit :- [:maybe ms/PositiveInt]]
  (t2/select :model/Card
             :archived false
             :display [:in display-types]
             :id [:not= excluded-card-id]
             (cond-> {:order-by [[:id :desc]]}
               last-cursor
               (sql.helpers/where [:< :id last-cursor])

               (seq exclude-ids)
               (sql.helpers/where [:not [:in :id exclude-ids]])

               name-pattern
               (sql.helpers/where [:like [:lower :name] name-pattern])

               limit
               (assoc :limit limit))))

(mu/defn dashboard-collection-id
  "The Collection id of the Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one-fn :collection_id [:model/Dashboard :collection_id] :id dashboard-id))

(mu/defn max-collection-position
  "The `:max_position` of the Cards in the Collection with `collection-id` (nil for the root)."
  [collection-id :- [:maybe ::lib.schema.id/collection]]
  (t2/select-one [:model/Card [[:max :collection_position] :max_position]] :collection_id collection-id))

(mu/defn cards-to-move-to-collection
  "The id, Collection, position, query, and schema of the Cards among `card-ids` not already in
  `new-collection-id-or-nil`."
  [card-ids :- [:set ::lib.schema.id/card]
   new-collection-id-or-nil :- [:maybe ms/PositiveInt]]
  (mdb/select-batched #(t2/select [:model/Card :id :collection_id :collection_position :dataset_query :card_schema :type
                                   :entity_id :result_metadata :dimensions :dimension_mappings]
                                  {:where [:and [:in :id %]
                                           [:or [:not= :collection_id new-collection-id-or-nil]
                                            (when new-collection-id-or-nil
                                              [:= :collection_id nil])]]})
                      card-ids))

(mu/defn stored-result
  "The StoredResult with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/StoredResult :id id))
