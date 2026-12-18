(ns ^{:instrument/args true} metabase-enterprise.data-apps.db
  "Application database queries for the data-apps module, so the rest of the module only touches `toucan2.core` for
  model definitions and hydration methods."
  (:require
   [clojure.set :as set]
   [metabase.app-db.core :as mdb]
   [metabase.data-apps.core :as data-apps]
   [metabase.data-apps.schema :as data-apps.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :as premium-features]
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

(mu/defn resource-collection-ids
  "The IDs of the resource collections owned by data apps."
  []
  (t2/select-fn-set :resource_collection_id :model/DataApp :resource_collection_id [:not= nil]))

(mu/defn resource-collection-id
  "The ID of the resource collection owned by the DataApp with `data-app-id`."
  [data-app-id :- ms/PositiveInt]
  (t2/select-one-fn :resource_collection_id :model/DataApp :id data-app-id))

(mu/defn collection-card-ids
  "The IDs of the cards in the collection with `collection-id`."
  [collection-id :- [:maybe ::lib.schema.id/collection]]
  (t2/select-pks-vec :model/Card :collection_id collection-id))

(mu/defn collection-action-ids
  "The IDs of the actions in the collection with `collection-id`."
  [collection-id :- [:maybe ::lib.schema.id/collection]]
  (t2/select-pks-vec :model/Action :collection_id collection-id))

(mu/defn cards-in-collections :- [:sequential [:map [:id ms/PositiveInt] [:collection_id ms/PositiveInt]]]
  "The `:id` and `:collection_id` of the Cards in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [:model/Card :id :collection_id] :collection_id [:in %]) collection-ids))

(mu/defn actions-in-collections :- [:sequential [:map [:id ms/PositiveInt] [:collection_id ms/PositiveInt]]]
  "The `:id` and `:collection_id` of the Actions in the Collections with `collection-ids`."
  [collection-ids :- [:sequential ::lib.schema.id/collection]]
  (mdb/select-batched #(t2/select [:model/Action :id :collection_id] :collection_id [:in %]) collection-ids))

(mu/defn opted-in-action-ids :- [:map-of ms/PositiveInt [:set ::lib.schema.id/action]]
  "The ids of the Actions that each of the DataApps with `data-app-ids` opts in to, by DataApp id."
  [data-app-ids :- [:sequential ms/PositiveInt]]
  (u/group-by :data_app_id :action_id conj #{}
              (mdb/select-batched #(t2/select [:model/DataAppAction :data_app_id :action_id] :data_app_id [:in %])
                                  data-app-ids)))

(mu/defn opted-in-action? :- :boolean
  "Whether the DataApp with `data-app-id` opts in to the Action with `action-id`."
  [data-app-id :- ms/PositiveInt
   action-id   :- ::lib.schema.id/action]
  (t2/exists? :model/DataAppAction :data_app_id data-app-id :action_id action-id))

(mu/defn opted-in-actions-by-data-app-ids
  "The DataAppActions of the DataApps with `data-app-ids`, each with the entity id of its Action as
  `:action_entity_id`."
  [data-app-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/DataAppAction
                                  {:select [:data_app_action.* [:action.entity_id :action_entity_id]]
                                   :from   [[(t2/table-name :model/DataAppAction) :data_app_action]]
                                   :join   [[(t2/table-name :model/Action) :action]
                                            [:= :action.id :data_app_action.action_id]]
                                   :where  [:in :data_app_action.data_app_id %]})
                      data-app-ids))

(mu/defn delete-opted-in-actions!
  "Delete the DataAppActions with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (mdb/sum-batched mdb/delete-partition-size #(t2/delete! :model/DataAppAction :id [:in %]) ids))

(mu/defn actions-with-collections :- [:sequential [:map
                                                   [:id                   ::lib.schema.id/action]
                                                   [:entity_id            ms/NanoIdString]
                                                   [:name                 :string]
                                                   [:type                 :keyword]
                                                   [:archived             :boolean]
                                                   [:model_id             [:maybe ::lib.schema.id/card]]
                                                   [:collection_id        [:maybe ::lib.schema.id/collection]]
                                                   [:collection_name      [:maybe :string]]
                                                   [:collection_namespace [:maybe :string]]]]
  "The Actions with `action-ids`, each with the name and the namespace of its Collection, if any."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (mdb/select-batched #(t2/select :model/Action
                                  {:select    [:action.id :action.entity_id :action.name :action.type :action.archived
                                               :action.model_id :action.collection_id
                                               [:collection.name :collection_name]
                                               [:collection.namespace :collection_namespace]]
                                   :from      [[(t2/table-name :model/Action) :action]]
                                   :left-join [[(t2/table-name :model/Collection) :collection]
                                               [:= :collection.id :action.collection_id]]
                                   :where     [:in :action.id %]})
                      action-ids))

(mu/defn resource-collection
  "The resource collection with `collection-id`, or nil."
  [collection-id :- ::lib.schema.id/collection]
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

(mu/defn permissions-for-warnings
  "View-data permission rows for the warning tables and their databases."
  [group-ids    :- [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]
   database-ids :- [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]
   table-ids    :- [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]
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
