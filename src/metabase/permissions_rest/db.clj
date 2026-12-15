(ns ^{:instrument/args true} metabase.permissions-rest.db
  "Application database queries for the permissions REST module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for hydration."
  (:require
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(defn- managed-groups-clause
  [group-id-column manager-user-id]
  (when manager-user-id
    [:in group-id-column ^:allow-subquery {:select [:group_id]
                                           :from   [(t2/table-name :model/PermissionsGroupMembership)]
                                           :where  [:and
                                                    [:= :user_id manager-user-id]
                                                    [:= :is_group_manager true]]}]))

(defn- data-analyst-visibility-clause
  "Clause over a `permissions_group` query keeping every group except the data-analyst magic group, unless it has at least one active member."
  []
  [:or
   [:= nil :magic_group_type]
   [:not= "data-analyst" :magic_group_type]
   [:exists ^:allow-subquery {:select [1]
                              :from   [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
                              :join   [[(t2/table-name :model/User) :member] [:= :member.id :pgm.user_id]]
                              :where  [:and
                                       [:= :pgm.group_id (u/qualified-key (t2/table-name :model/PermissionsGroup) :id)]
                                       [:= :member.is_active true]]}]])

(mu/defn permissions-groups
  "Up to `limit` PermissionsGroups starting at `offset` (both optional), ordered by lower-cased name.

  `tenancy` (\"external\"/\"internal\"/nil) narrows to tenant/non-tenant groups (nil returns both); when
  `tenancy` is \"external\" and `tenants-enabled?` is false, no groups are returned. `manager-user-id`, when given,
  restricts to the groups that User manages. `advanced-permissions-enabled?` false excludes the data-analyst magic
  group unless it has at least one active member. `tenants-enabled?` false also excludes tenant groups outright,
  independent of `tenancy`."
  [limit  :- [:maybe ms/PositiveInt]
   offset :- [:maybe ms/IntGreaterThanOrEqualToZero]
   {:keys [tenancy manager-user-id tenants-enabled? advanced-permissions-enabled?]}
   :- [:map {:closed true}
       [:tenancy                        {:optional true} [:maybe [:enum "external" "internal"]]]
       [:manager-user-id                {:optional true} [:maybe ::lib.schema.id/user]]
       [:tenants-enabled?               {:optional true} :boolean]
       [:advanced-permissions-enabled?  {:optional true} :boolean]]]
  (let [base-where [:and
                    (managed-groups-clause :id manager-user-id)
                    (when-not tenants-enabled? [:not :is_tenant_group])
                    (when-not advanced-permissions-enabled? (data-analyst-visibility-clause))]
        where (case tenancy
                "external" (if tenants-enabled?
                             [:and base-where [:= :is_tenant_group true]]
                             [:= 1 0])
                "internal" [:and base-where [:or [:= :is_tenant_group false] [:= :is_tenant_group nil]]]
                base-where)]
    (t2/select :model/PermissionsGroup
               (cond-> {:where where :order-by [[[:lower :name]]]}
                 limit  (assoc :limit limit)
                 offset (assoc :offset offset)))))

(mu/defn permissions-group
  "The PermissionsGroup with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/PermissionsGroup :id id))

(mu/defn group-memberships
  "The membership id, group id, user id, and group manager flag of every PermissionsGroupMembership, optionally
  restricted to the groups `manager-user-id` manages, and excluding tenant groups when `exclude-tenant-groups?`."
  [{:keys [manager-user-id exclude-tenant-groups?]}
   :- [:map {:closed true}
       [:manager-user-id          {:optional true} [:maybe ::lib.schema.id/user]]
       [:exclude-tenant-groups?   {:optional true} :boolean]]]
  (t2/select [:model/PermissionsGroupMembership [:id :membership_id] :group_id :user_id :is_group_manager]
             {:where (into [:and]
                           (keep identity)
                           [(managed-groups-clause :group_id manager-user-id)
                            (when exclude-tenant-groups?
                              [:not-in :group_id ^:allow-subquery {:select [:id]
                                                                   :from   [(t2/table-name :model/PermissionsGroup)]
                                                                   :where  [:= :is_tenant_group true]}])])}))

(mu/defn group-membership
  "The PermissionsGroupMembership with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/PermissionsGroupMembership :id id))

(mu/defn group-member-ids :- [:sequential ms/PositiveInt]
  "The ids of the Users with a membership in the PermissionsGroup with `group-id`, active or not, leaving out a
  permission preview's stand-in."
  [group-id :- ms/PositiveInt]
  (t2/select-fn-vec :user_id [:model/PermissionsGroupMembership :pgm.user_id]
                    {:from  [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
                     :join  [[(t2/table-name :model/User) :u] [:= :u.id :pgm.user_id]]
                     :where [:and [:= :pgm.group_id group-id] [:not= :u.type "permission-preview"]]}))

(mu/defn permission-preview-user?
  "Whether the User with `user-id` is a permission preview's stand-in."
  [user-id :- ms/PositiveInt]
  (t2/exists? :model/User :id user-id :type :permission-preview))

(mu/defn non-destination-database-ids
  "The ids of the Databases that are not routing destinations, excluding `excluded-database-id` (nil for no
  exclusion)."
  [excluded-database-id :- [:maybe ::lib.schema.id/database]]
  (t2/select-pks-vec :model/Database {:where [:and
                                              (when excluded-database-id [:not= :id excluded-database-id])
                                              [:= :router_database_id nil]]}))

(defn- data-permissions-partition-reducible
  "The reducible rows [[data-permissions-reducible]] gives for one partition of `group-ids`."
  [perm-type db-id group-id group-ids excluded-database-id]
  (t2/reducible-query
   {:select    [[:p.perm_type :type]
                [:p.group_id :group-id]
                [:p.perm_value :value]
                [:p.db_id :db-id]
                [:p.schema_name :schema]
                [:p.table_id :table-id]]
    :from      [[(t2/table-name :model/DataPermissions) :p]]
    :left-join [[(t2/table-name :model/Table) :mt] [:= :mt.id :p.table_id]]
    :where     (conj (into [:and]
                           (keep identity)
                           [(when perm-type [:= :p.perm_type (u/qualified-name perm-type)])
                            (when db-id [:= :p.db_id db-id])
                            (when group-id [:= :p.group_id group-id])
                            (when group-ids [:in :p.group_id group-ids])
                            (when excluded-database-id [:not= :p.db_id excluded-database-id])
                            [:or [:= :p.table_id nil] [:= :mt.active true]]])
                     [:not [:exists ^:allow-subquery {:select [1]
                                                      :from   [[(t2/table-name :model/Database) :router_db]]
                                                      :where  [:and
                                                               [:not= :router_db.router_database_id nil]
                                                               [:= :router_db.id :p.db_id]]}]])
    :order-by  [:p.group_id :p.db_id]}))

(mu/defn data-permissions-reducible
  "A reducible of the type, group id, value, database id, schema, and table id of the DataPermissions rows of
  non-destination Databases and of their active Tables, optionally narrowed to `perm-type`, `db-id`, `group-id`, `group-ids`, and excluding
  `excluded-database-id` (nil for no restriction), ordered by group and database."
  [{:keys [perm-type db-id group-id group-ids excluded-database-id]}
   :- [:map {:closed true}
       [:perm-type              {:optional true} [:maybe [:or :keyword :string]]]
       [:db-id                  {:optional true} [:maybe ::lib.schema.id/database]]
       [:group-id               {:optional true} [:maybe ms/PositiveInt]]
       [:group-ids              {:optional true} [:maybe [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]]
       [:excluded-database-id   {:optional true} [:maybe ::lib.schema.id/database]]]]
  (eduction
   (mapcat #(data-permissions-partition-reducible perm-type db-id group-id % excluded-database-id))
   (if (seq group-ids)
     (mdb/select-partitions (sort (distinct group-ids)))
     [group-ids])))

(mu/defn tables-for-databases
  "The id, Database id, schema, and active flag of the Tables of the Databases with `database-ids`."
  [database-ids :- [:set ::lib.schema.id/database]]
  (mdb/select-batched #(t2/select [:model/Table :id :db_id :schema :active] :db_id [:in %]) database-ids))
