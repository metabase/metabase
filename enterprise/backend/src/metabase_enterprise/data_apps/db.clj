(ns metabase-enterprise.data-apps.db
  "Application database queries for the data-apps module, so the rest of the module only touches `toucan2.core` for
  model definitions and hydration methods."
  (:require
   [clojure.set :as set]
   [metabase.actions.schema :as actions.schema]
   [metabase.app-db.core :as mdb]
   [metabase.data-apps.core :as data-apps]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :as premium-features]
   [metabase.queries.card-schema :as queries.card-schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def non-blob-columns
  "Every DataApp column except the raw bundle blob."
  [:id :entity_id :slug :name :description :version :bundle_path :enabled :allowed_hosts
   :resource_collection_id :bundle_hash :created_at :updated_at])

(def ^:private non-blob-model
  (into [:model/DataApp] non-blob-columns))

(mu/defn data-app
  "The DataApp with `data-app-id` without its bundle, or nil."
  [data-app-id :- ms/PositiveInt]
  (t2/select-one non-blob-model :id data-app-id))

(mu/defn data-app-by-slug
  "The DataApp named `slug` without its bundle, or nil."
  [slug :- :string]
  (when-not (string? slug)
    (throw (ex-info "slug must be a string" {:slug slug})))
  (t2/select-one non-blob-model :slug slug))

(mu/defn data-app-bundle
  "The bundle bytes of the DataApp with `data-app-id`."
  [data-app-id :- ms/PositiveInt]
  (t2/select-one-fn :bundle [:model/DataApp :bundle] :id data-app-id))

(mu/defn reducible-data-apps-with-bundles
  "A reducible of the DataApp rows, bundles included, whose `filter-column` is one of `filter-ids` (every row when
  `filter-column` is nil), ordered ascending by `order-columns`."
  [filter-column :- [:maybe :keyword]
   filter-ids    :- [:maybe [:sequential [:maybe [:or :int :string]]]]
   order-columns :- [:maybe [:sequential :keyword]]]
  (t2/reducible-select [:model/DataApp :*]
                       (cond-> {}
                         filter-column       (assoc :where [:in filter-column filter-ids])
                         (seq order-columns) (assoc :order-by (mapv (fn [column] [column :asc]) order-columns)))))

(mu/defn collection-owned-by-data-app?
  "Whether the Collection with `collection-id` is the resource collection of a DataApp."
  [collection-id :- pos-int?]
  (t2/exists? :model/DataApp :resource_collection_id collection-id))

(mu/defn data-apps-namespace-collection?
  "Whether the Collection with `collection-id` is in the data-apps namespace."
  [collection-id :- pos-int?]
  (t2/exists? :model/Collection :id collection-id :namespace "data-apps"))

(mu/defn resource-collection-name :- :string
  "The name of the resource collection of the data app named `slug`."
  [slug :- :string]
  (format "Data App: %s" slug))

(mu/defn data-app-ids-by-collection-ids :- [:map-of ms/PositiveInt [:set ms/PositiveInt]]
  "The ids of the DataApps whose resource collection is one of `collection-ids`, by that collection's id."
  [collection-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (reduce (fn [collection-id->ids {:keys [id resource_collection_id]}]
            (update collection-id->ids resource_collection_id (fnil conj #{}) id))
          {}
          (mdb/select-batched #(t2/select [:model/DataApp :id :resource_collection_id]
                                          :resource_collection_id [:in %])
                              collection-ids)))

(mu/defn resource-collections-by-ids :- [:map-of ms/PositiveInt :map]
  "The Collections with `collection-ids`, by id."
  [collection-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (mdb/select-batched-map #(t2/select-pk->fn identity :model/Collection :id [:in %])
                          collection-ids))

(defn resource-collection-ids
  "The IDs of the resource collections owned by data apps."
  []
  (t2/select-fn-set :resource_collection_id :model/DataApp :resource_collection_id [:not= nil]))

(mu/defn resource-collection-id
  "The ID of the resource collection owned by the DataApp with `data-app-id`."
  [data-app-id :- ms/PositiveInt]
  (t2/select-one-fn :resource_collection_id :model/DataApp :id data-app-id))

(defn collection-card-ids
  "The IDs of the cards in the collection with `collection-id`."
  [collection-id]
  (t2/select-pks-vec :model/Card :collection_id collection-id))

(defn collection-action-ids
  "The IDs of the actions in the collection with `collection-id`."
  [collection-id]
  (t2/select-pks-vec :model/Action :collection_id collection-id))

(mu/defn cards-in-collections :- [:sequential [:map [:id ms/PositiveInt] [:collection_id ms/PositiveInt]]]
  "The `:id` and `:collection_id` of the Cards in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [:model/Card :id :collection_id] :collection_id [:in %]) collection-ids))

(mu/defn actions-in-collections :- [:sequential [:map [:id ms/PositiveInt] [:collection_id ms/PositiveInt]]]
  "The `:id` and `:collection_id` of the Actions in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [:model/Action :id :collection_id] :collection_id [:in %]) collection-ids))

(defn resource-collection
  "The resource collection with `collection-id`, or nil."
  [collection-id]
  (t2/select-one :model/Collection :id collection-id))

(mu/defn readable-data-app-ids-select
  "A HoneySQL query of readable DataApp ids. Non-superusers need a resource-collection grant from a matching-tenancy group."
  [user-id    :- ms/PositiveInt
   superuser? :- :boolean]
  (if superuser?
    ^:allow-subquery {:select [:id] :from [(t2/table-name :model/DataApp)]}
    ^:allow-subquery {:select [:app.id]
                      :from   [[(t2/table-name :model/DataApp) :app]]
                      :join   [[(t2/table-name :model/Permissions) :grant]
                               [:= :grant.collection_id :app.resource_collection_id]
                               [(t2/table-name :model/PermissionsGroupMembership) :membership]
                               [:= :membership.group_id :grant.group_id]
                               [(t2/table-name :model/User) :member]
                               [:= :member.id :membership.user_id]
                               [(t2/table-name :model/PermissionsGroup) :assigned_group]
                               [:= :assigned_group.id :grant.group_id]]
                      :where  [:and
                               [:= :app.enabled true]
                               [:= :membership.user_id user-id]
                               [:= :grant.perm_type "perms/collection-access"]
                               [:in :grant.perm_value ["read" "read-and-write"]]
                               [:= :assigned_group.is_tenant_group [:not= :member.tenant_id nil]]
                               (when-not (premium-features/has-feature? :tenants)
                                 [:= :member.tenant_id nil])]}))

(mu/defn readable-data-apps
  "The DataApps that the User with `user-id` can read, without their bundles, ordered by name."
  [user-id    :- ms/PositiveInt
   superuser? :- :boolean]
  (t2/select non-blob-model
             {:where    [:in :id (readable-data-app-ids-select user-id superuser?)]
              :order-by [[:name :asc]]}))

(defn permissions-for-warnings
  "View-data permission rows for the warning tables and their databases."
  [group-ids database-ids table-ids]
  (if (and (seq group-ids) (seq database-ids) (seq table-ids))
    (into []
          (comp (map-indexed (fn [i rows]
                               (cond->> rows
                                 (pos? i) (remove (comp nil? :table_id)))))
                cat)
          (map #(t2/select [:model/DataPermissions :group_id :db_id :perm_type :table_id :perm_value]
                           :group_id [:in group-ids]
                           :db_id [:in database-ids]
                           :perm_type :perms/view-data
                           {:where [:or [:in :table_id %] [:= :table_id nil]]})
               (mdb/select-partitions table-ids)))
    []))

(mu/defn active-tables
  "The active Tables with `table-ids`, in name then id order."
  [table-ids :- [:set ::lib.schema.id/table]]
  (if (seq table-ids)
    (t2/select :model/Table
               {:where    [:and [:= :active true] [:in :id table-ids]]
                :order-by [[:name :asc] [:id :asc]]})
    []))

(mu/defn resource-cards
  "The unarchived Cards in the collection with `collection-id`, in name then id order."
  [collection-id :- ::lib.schema.id/collection]
  (t2/select :model/Card {:where    [:and [:= :collection_id collection-id] [:= :archived false]]
                          :order-by [[:name :asc] [:id :asc]]}))

(mu/defn resource-action-ids
  "The IDs of the unarchived Actions in the collection with `collection-id`, in name then id order."
  [collection-id :- ::lib.schema.id/collection]
  (t2/select-pks-vec :model/Action {:where    [:and [:= :collection_id collection-id] [:= :archived false]]
                                    :order-by [[:name :asc] [:id :asc]]}))

(mu/defn external-card-ids :- [:set ::lib.schema.id/card]
  "Among `card-ids`, those of no Card in the collection with `collection-id`."
  [collection-id :- [:maybe ::lib.schema.id/collection]
   card-ids      :- [:set {:min 1} ::lib.schema.id/card]]
  (set/difference card-ids (when collection-id
                             (mdb/select-batched-set #(t2/select-pks-set :model/Card
                                                                         :id [:in %]
                                                                         :collection_id collection-id) card-ids))))

(defn destination-database-ids
  "The IDs among `database-ids` of the databases that are routing destinations."
  [database-ids]
  (if (seq database-ids)
    (mdb/select-batched-set #(t2/select-fn-set :id :model/Database :id [:in %] :router_database_id [:not= nil])
                            database-ids)
    #{}))

(mu/defn metric-cards-in-collections
  "The non-archived metric Cards in `collection-ids`, only those with `card-ids` when it has any, in name then id
  order."
  [collection-ids :- [:set ::lib.schema.id/collection]
   card-ids       :- [:maybe [:set ::lib.schema.id/card]]]
  (if (seq collection-ids)
    (t2/select :model/Card {:where    (cond-> [:and
                                               [:= :type "metric"]
                                               [:= :archived false]
                                               [:in :collection_id collection-ids]]
                                        (seq card-ids) (conj [:in :id card-ids]))
                            :order-by [[:name :asc] [:id :asc]]})
    []))

(mu/defn field-ids-and-table-ids
  "The id and Table id of the Fields with `field-ids`."
  [field-ids :- [:set ::lib.schema.id/field]]
  (mdb/select-batched #(t2/select [:model/Field :id :table_id] :id [:in %]) field-ids))

(mu/defn cards-dimensions
  "The query-relevant columns (`:dimensions` and `:dimension_mappings` among them) of the Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (if (seq card-ids)
    (mdb/select-batched #(t2/select (queries.card-schema/selection) :id [:in %]) card-ids)
    []))

(mu/defn table-names
  "The id, database id, name, and display name of the Tables with `table-ids`."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (mdb/select-batched #(t2/select [:model/Table :id :db_id :name :display_name] :id [:in %]) table-ids))

(mu/defn field-table-id
  "The Table id of the Field with `field-id`, or nil."
  [field-id :- ::lib.schema.id/field]
  (t2/select-one-fn :table_id :model/Field :id field-id))

(mu/defn published-tables-in-collections
  "The active, published Tables in `collection-ids`, only those with `table-ids` when it has any, in name then id
  order."
  [collection-ids :- [:set ::lib.schema.id/collection]
   table-ids      :- [:maybe [:set ::lib.schema.id/table]]]
  (if (seq collection-ids)
    (t2/select :model/Table
               {:select    [:t.*]
                :from      [[(t2/table-name :model/Table) :t]]
                :left-join [[(t2/table-name :model/TableUserSettings) :s] [:= :s.table_id :t.id]]
                :where     (cond-> [:and
                                    [:= :t.active true]
                                    [:= :s.is_published true]
                                    [:in :s.collection_id collection-ids]]
                             (seq table-ids) (conj [:in :t.id table-ids]))
                :order-by  [[:t.name :asc] [:t.id :asc]]})
    []))

(mu/defn measure-definition
  "The definition of the Measure with `measure-id`, or nil."
  [measure-id :- ::lib.schema.id/measure]
  (t2/select-one-fn :definition :model/Measure :id measure-id))

(mu/defn measure-definitions
  "The id and definition of the Measures with `measure-ids`."
  [measure-ids :- [:sequential ::lib.schema.id/measure]]
  (mdb/select-batched #(t2/select [:model/Measure :id :definition] :id [:in %]) measure-ids))

(mu/defn unarchived-collections
  "The unarchived Collections among `collection-ids`, with their Library types."
  [collection-ids :- [:set ::lib.schema.id/collection]]
  (if (seq collection-ids)
    (mdb/select-batched #(t2/select [:model/Collection :id :type]
                                    :id [:in %]
                                    :archived false)
                        collection-ids)
    []))

(mu/defn insert-allowed-actions! :- [:sequential ::data-apps.schema/data-app-allowed-action]
  "Insert the DataAppAllowedAction `rows` and return the inserted instances."
  [rows :- [:sequential ::data-apps.schema/data-app-allowed-action.create]]
  (into [] (mapcat #(mdb/insert-returning-instances! :model/DataAppAllowedAction (vec %)))
        (partition-all mdb/create-partition-size rows)))

(mu/defn delete-allowed-actions!
  "Delete the DataAppAllowedActions with `ids`, returning how many were deleted."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/DataAppAllowedAction :id [:in %]) ids))

(mu/defn allowed-actions-by-data-app-ids :- [:sequential ::data-apps.schema/data-app-allowed-action]
  "The DataAppAllowedActions of the DataApps with `data-app-ids`."
  [data-app-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/DataAppAllowedAction :data_app_id [:in %]) data-app-ids))

(def ^:private http-action-types
  "The HTTP action types, as the `type` column of Action stores them."
  (mapv name actions.schema/http-types))

(defn- live-http-actions-clause
  "The condition of the unarchived HTTP actions named by `entity-ids`."
  [entity-ids]
  [:and
   [:in :entity_id entity-ids]
   [:in :type http-action-types]
   [:= :archived false]])

(mu/defn live-http-action-entity-ids :- [:maybe [:set ms/NanoIdString]]
  "Those of `entity-ids` that name an unarchived HTTP action, or nil."
  [entity-ids :- [:sequential ms/NanoIdString]]
  (mdb/select-batched-set #(t2/select-fn-set :entity_id :model/Action {:where (live-http-actions-clause %)})
                          entity-ids))

(mu/defn http-action-ids-by-entity-id :- [:map-of ms/NanoIdString ms/PositiveInt]
  "The ids of the unarchived HTTP actions named by `entity-ids`, by entity id."
  [entity-ids :- [:sequential ms/NanoIdString]]
  (into {}
        (map (juxt :entity_id :id))
        (mdb/select-batched #(t2/select [:model/Action :id :entity_id] {:where (live-http-actions-clause %)})
                            entity-ids)))

(mu/defn live-http-actions :- [:sequential [:map
                                            [:id        ms/PositiveInt]
                                            [:entity_id ms/NanoIdString]
                                            [:name      :string]
                                            [:type      :keyword]]]
  "The unarchived HTTP actions named by `entity-ids`, with their definitions."
  [entity-ids :- [:sequential ms/NanoIdString]]
  (mdb/select-batched #(t2/select [:model/Action :id :entity_id :name :type :http_action :http_action_provider]
                                  {:where (live-http-actions-clause %)})
                      entity-ids))

(mu/defn action-exists? :- :boolean
  "Whether an action of any type, archived or not, has the entity id `entity-id`."
  [entity-id :- :string]
  (t2/exists? :model/Action :entity_id entity-id))

(mu/defn allows-action? :- :boolean
  "Whether the DataApp with `data-app-id` lists the action with `action-entity-id` among the HTTP actions it may call."
  [data-app-id      :- ms/PositiveInt
   action-entity-id :- ::data-apps.schema/allowed-action-entity-id]
  (t2/exists? :model/DataAppAllowedAction :data_app_id data-app-id :action_entity_id action-entity-id))

(mu/defn missing-allowed-actions :- [:sequential [:map
                                                  [:data_app_id      ms/PositiveInt]
                                                  [:action_entity_id ::data-apps.schema/allowed-action-entity-id]]]
  "The `:data_app_id` and `:action_entity_id` of the DataAppAllowedActions of the DataApps with `data-app-ids` whose
  entity id names no unarchived HTTP action."
  [data-app-ids :- [:sequential ms/PositiveInt]]
  (let [allowed-action-table (t2/table-name :model/DataAppAllowedAction)]
    (mdb/select-batched
     #(t2/select [:model/DataAppAllowedAction :data_app_id :action_entity_id]
                 {:where [:and
                          [:in :data_app_id %]
                          [:not [:exists ^:allow-subquery
                                 {:select [1]
                                  :from   [[(t2/table-name :model/Action) :a]]
                                  :where  [:and
                                           [:= :a.entity_id (u/qualified-key allowed-action-table :action_entity_id)]
                                           [:in :a.type http-action-types]
                                           [:= :a.archived false]]}]]]})
     data-app-ids)))

(mu/defn synced-data-app-items :- [:sequential ::data-apps.schema/data-app]
  "The DataApps with `ids`, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (mdb/select-batched #(t2/select [:model/DataApp :id :slug :name] :id [:in %]) ids))

(mu/defn dependency-data-app-items :- [:maybe :map]
  "The query of the DataApps the dependencies lists hold for `opts`, as `entity_id`, `name` and `location`, which is
  none: those the user reads, none without the data apps feature."
  [{:keys [user-id is-superuser?]} :- :metabase.dependencies.items/items-opts]
  (when-let [visible-ids (data-apps/visible-data-app-filter-select {:user-id user-id :is-superuser? is-superuser?})]
    {:select [[(u/qualified-key (t2/table-name :model/DataApp) :id) :entity_id] [(u/qualified-key (t2/table-name :model/DataApp) :name) :name] [nil :location]]
     :from   [(t2/table-name :model/DataApp)]
     :where  (into [:and]
                   (remove nil?)
                   [[:in (u/qualified-key (t2/table-name :model/DataApp) :id) visible-ids]])}))
