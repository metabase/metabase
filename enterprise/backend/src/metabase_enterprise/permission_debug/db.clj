(ns ^{:instrument/args true} metabase-enterprise.permission-debug.db
  "Application database queries for the permission-debug module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [honey.sql.helpers :as sql.helpers]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.permissions.core :as perms]
   [metabase.permissions.schema :as permissions.schema]
   [metabase.users.core :as users]
   [metabase.users.models.user :as user]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn user-superuser?
  "Whether the User with `user-id` is a superuser."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one-fn :is_superuser :model/User :id user-id))

(def ^:private PreviewableUserFilters
  [:map {:closed true}
   [:tenancy [:enum :internal :external]]
   [:query   {:optional true} [:maybe :string]]
   [:limit   {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]
   [:offset  {:optional true} [:maybe ms/IntGreaterThanOrEqualToZero]]])

(defn- previewable-users-clauses
  [{:keys [tenancy query limit offset]}]
  (let [user-column #(u/qualified-key (t2/table-name :model/User) %)]
    (cond-> (sql.helpers/where (user/filter-clauses {:query         query
                                                     :tenant-filter (when (= tenancy :external) :external)
                                                     :sort          :first-name
                                                     :limit         limit
                                                     :offset        offset})
                               [:not (user-column :is_superuser)])
      ;; the User model lets a User be active while their Tenant isn't
      (= tenancy :external)
      (sql.helpers/where [:exists ^:allow-subquery {:select [1]
                                                    :from   [[(t2/table-name :model/Tenant) :tenant]]
                                                    :where  [:and
                                                             [:= :tenant.id (user-column :tenant_id)]
                                                             [:= :tenant.is_active true]]}]))))

(mu/defn previewable-users
  "The active, non-superuser Users matching `filters`, sorted by first name: with `:tenancy` `:internal` those with no
  Tenant, with `:external` those of an active Tenant. `:query` matches the name or email; `:limit` and `:offset` page."
  [filters :- PreviewableUserFilters]
  (t2/select (into [:model/User] user/admin-or-self-visible-columns)
             (h2x/assert-map-or-nil! (previewable-users-clauses filters))))

(mu/defn previewable-user-count :- :int
  "The number of Users [[previewable-users]] returns for `filters`, ignoring `:limit` and `:offset`."
  [filters :- PreviewableUserFilters]
  (t2/count :model/User (h2x/assert-map-or-nil! (users/filter-clauses-without-paging (previewable-users-clauses filters)))))

(mu/defn stand-in
  "The `:id` of the stand-in user with `email`, as a one-column row, or nil."
  [email :- :string]
  (t2/select-one [:model/User :id] :email email :type :permission-preview))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn dashboard
  "The Dashboard with `dashboard-id`, or nil."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (t2/select-one :model/Dashboard :id dashboard-id))

(mu/defn dashboard-cards
  "The Cards whose data the Dashboard with `dashboard-id` shows, each once, the added series of a chart included. An
  action button shows none."
  [dashboard-id :- ::lib.schema.id/dashboard]
  (let [dashcards (t2/select [:model/DashboardCard :id :card_id] :dashboard_id dashboard-id :action_id nil)
        series    (when (seq dashcards)
                    (t2/select-fn-set :card_id :model/DashboardCardSeries :dashboardcard_id [:in (map :id dashcards)]))]
    (when-let [card-ids (not-empty (into (set (keep :card_id dashcards)) series))]
      (t2/select :model/Card :id [:in card-ids] :archived false {:order-by [[:id :asc]]}))))

(defn- blocked-tables-select
  [user-id tables-expr permissions-blocking permissions-granting]
  {:select [[:blocked.id :table_id] [:db.name :db_name] :blocked.schema [:blocked.name :table_name]
            [:pg.name :group_name]]
   :from   [[(t2/table-name :model/Table) :blocked]]
   :join   [[(perms/select-tables-and-groups-granting-perm
              {:user-id user-id :is-superuser? false :is-data-analyst? false}
              permissions-blocking) :perm_grant] [:= :blocked.id :perm_grant.id]
            [(t2/table-name :model/Database) :db] [:= :blocked.db_id :db.id]
            [(t2/table-name :model/PermissionsGroup) :pg] [:= :perm_grant.group_id :pg.id]]
   :where  [:and tables-expr
            [:not (perms/visible-tables-filter-clause
                   :blocked.id
                   {:user-id user-id :is-superuser? false :is-data-analyst? false}
                   permissions-granting
                   {:active-only? false, :include-published-via-collection? false})]]})

(mu/defn blocked-tables-in-database
  "The `[db-name schema table-name group-name]` rows of every Table in the Database with `database-id` blocked (per
  `permissions-blocking`) for the User with `user-id`, excluding those granted (per `permissions-granting`).

  `permissions-blocking`/`permissions-granting` are permission-type -> permission-value mappings, per
  `::permissions.schema/permission-mapping`; db.clj builds the Honey SQL from them."
  [user-id              :- ::lib.schema.id/user
   database-id          :- ::lib.schema.id/database
   permissions-blocking :- ::permissions.schema/permission-mapping
   permissions-granting :- ::permissions.schema/permission-mapping]
  (t2/query (blocked-tables-select user-id [:= :blocked.db_id database-id] permissions-blocking permissions-granting)))

(mu/defn blocked-tables-among
  "The `[db-name schema table-name group-name]` rows of the Tables with `table-ids` blocked (per
  `permissions-blocking`) for the User with `user-id`, excluding those granted (per `permissions-granting`).

  `permissions-blocking`/`permissions-granting` are permission-type -> permission-value mappings, per
  `::permissions.schema/permission-mapping`; db.clj builds the Honey SQL from them."
  [user-id              :- ::lib.schema.id/user
   table-ids            :- [:set ::lib.schema.id/table]
   permissions-blocking :- ::permissions.schema/permission-mapping
   permissions-granting :- ::permissions.schema/permission-mapping]
  (mdb/select-batched #(t2/query (blocked-tables-select user-id [:in :blocked.id %] permissions-blocking permissions-granting))
                      table-ids))

(mu/defn collection
  "The Collection with `collection-id`, or nil, with `:is_personal`: true when it is a personal Collection or in one."
  [collection-id :- ::lib.schema.id/collection]
  (some-> (t2/select-one :model/Collection :id collection-id) (t2/hydrate :is_personal)))

(mu/defn user-groups
  "The `:id`, `:name` and `:magic_group_type` of the PermissionsGroups the User with `user-id` belongs to, in ID order."
  [user-id :- ::lib.schema.id/user]
  (t2/select [:model/PermissionsGroup :id :name :magic_group_type]
             :id [:in (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id)]
             {:order-by [[:id :asc]]}))

(mu/defn collection-grant-objects
  "The `[group-id object]` pairs of the Permissions rows of the groups with `group-ids` on the Collection permission
  paths `objects`."
  [group-ids :- [:set ms/PositiveInt]
   objects   :- [:sequential :string]]
  (when (seq group-ids)
    (mdb/select-batched #(t2/select-fn-vec (juxt :group_id :object) :model/Permissions
                                           :group_id [:in group-ids] :object [:in %])
                        objects)))

(def ^:private table-with-database-select
  "The `:id`, `:db_id`, `:schema`, `:name` (the display name) and `:db_name` of Tables."
  {:select [:t.id :t.db_id :t.schema [:t.display_name :name] [:db.name :db_name]]
   :from   [[(t2/table-name :model/Table) :t]]
   :join   [[:metabase_database :db] [:= :t.db_id :db.id]]})

(mu/defn tables-with-database
  "The `:id`, `:db_id`, `:schema`, `:name` (the display name) and `:db_name` of the Tables with `table-ids`, in ID
  order. The ids are read in partitions."
  [table-ids :- [:set ::lib.schema.id/table]]
  (when (seq table-ids)
    (sort-by :id (mdb/select-batched #(t2/query (assoc table-with-database-select :where [:in :t.id %]))
                                     (vec table-ids)))))

(mu/defn active-tables-of-database
  "The active Tables of the Database with `database-id`, as [[tables-with-database]] gives them."
  [database-id :- ::lib.schema.id/database]
  (t2/query (assoc table-with-database-select
                   :where    [:and [:= :t.db_id database-id] [:= :t.active true]]
                   :order-by [[:t.id :asc]])))

(mu/defn active-table-ids-of-database
  "The ids of the active Tables of the Database with `database-id`."
  [database-id :- ::lib.schema.id/database]
  (t2/select-pks-set :model/Table :db_id database-id :active true))

(mu/defn sandboxes
  "The Sandboxes of the groups with `group-ids` on the Tables of the Databases with `database-ids`, in id order. Each
  has the `:db_id`, `:table_schema`, `:table_name` (the display name) and `:table_active` of its Table. A Sandbox on a
  Table that is not active is in the result too, because Metabase enforces it. The group ids are read in partitions."
  [group-ids    :- [:set ms/PositiveInt]
   database-ids :- [:set ::lib.schema.id/database]]
  (when (and (seq group-ids) (seq database-ids))
    (sort-by :id (mdb/select-batched
                  #(t2/select :model/Sandbox
                              {:select [:s.* :t.db_id [:t.schema :table_schema] [:t.display_name :table_name]
                                        [:t.active :table_active]]
                               :from   [[(t2/table-name :model/Sandbox) :s]]
                               :join   [[(t2/table-name :model/Table) :t] [:= :s.table_id :t.id]]
                               :where  [:and [:in :s.group_id %] [:in :t.db_id database-ids]]})
                  (vec group-ids)))))

(mu/defn field-labels
  "A map of Field id to `Table.Field`, by their display names, of the Fields with `field-ids`."
  [field-ids :- [:set ::lib.schema.id/field]]
  (when (seq field-ids)
    (into {}
          (map (fn [{:keys [id display_name table_name]}] [id (str table_name "." display_name)]))
          (mdb/select-batched #(t2/query {:select [:f.id :f.display_name [:t.display_name :table_name]]
                                          :from   [[(t2/table-name :model/Field) :f]]
                                          :join   [[(t2/table-name :model/Table) :t] [:= :f.table_id :t.id]]
                                          :where  [:in :f.id %]})
                              (vec field-ids)))))

(mu/defn impersonations
  "The ConnectionImpersonations of the groups with `group-ids` on the Databases with `database-ids`, in id order. The
  group ids are read in partitions."
  [group-ids    :- [:set ms/PositiveInt]
   database-ids :- [:set ::lib.schema.id/database]]
  (when (and (seq group-ids) (seq database-ids))
    (sort-by :id (mdb/select-batched #(t2/select :model/ConnectionImpersonation
                                                 :group_id [:in %]
                                                 :db_id    [:in database-ids])
                                     (vec group-ids)))))

(mu/defn unrestricted-view-data-groups
  "The set of `[database-id group-id]` of the groups with `group-ids` that have a Database-level row of unrestricted
  View data on the Databases with `database-ids`. Enforcement of connection impersonation reads the same rows: such a
  group lifts the impersonation of another group. The group ids are read in partitions."
  [group-ids    :- [:sequential ms/PositiveInt]
   database-ids :- [:set ::lib.schema.id/database]]
  (when (seq database-ids)
    (set (mdb/select-batched #(t2/select-fn-vec (juxt :db_id :group_id) [:model/DataPermissions :db_id :group_id]
                                                :group_id   [:in %]
                                                :db_id      [:in database-ids]
                                                :table_id   nil
                                                :perm_type  :perms/view-data
                                                :perm_value :unrestricted)
                             (vec group-ids)))))

(mu/defn routers
  "The DatabaseRouters of the Databases with `database-ids`, each with its `:name`, in Database id order. The ids are
  read in partitions."
  [database-ids :- [:set ::lib.schema.id/database]]
  (when (seq database-ids)
    (sort-by :database_id
             (mdb/select-batched #(t2/query {:select [:r.database_id :r.user_attribute [:db.name :name]]
                                             :from   [[(t2/table-name :model/DatabaseRouter) :r]]
                                             :join   [[:metabase_database :db] [:= :r.database_id :db.id]]
                                             :where  [:in :r.database_id %]})
                                 (vec database-ids)))))

;;; ------------------------------------------ Subjects of a permission check ------------------------------------------

(def ^:private subject-user-columns
  "The columns of a User that a permission check shows about the person or API key that it checks."
  [:model/User :id :first_name :last_name :email :type :is_active :is_superuser])

(def ^:private subject-user-types
  "The kinds of User that hold permissions of their own: people and API keys. Internal and stand-in Users do not."
  ["personal" "api-key"])

(mu/defn subject-user
  "The person or API key with `user-id`, or nil. An internal or a stand-in User is nil."
  [user-id :- ::lib.schema.id/user]
  (t2/select-one subject-user-columns :id user-id :type [:in subject-user-types]))

(mu/defn subject-users-named
  "Up to `limit` people and API keys, in id order, whose email or full name is `text`, ignoring case. The full name is
  the first and the last name with a space between them, so a person with only one of them is found by it. The name of
  an API key is its first name."
  [text  :- :string
   limit :- ms/PositiveInt]
  (let [text (u/lower-case-en text)]
    (t2/select subject-user-columns
               {:where    [:and
                           [:in :type subject-user-types]
                           [:or
                            [:= [:lower :email] text]
                            [:= [:lower [:trim [:concat [:coalesce :first_name ""] " " [:coalesce :last_name ""]]]] text]
                            [:and [:= :type "api-key"] [:= [:lower :first_name] text]]]]
                :order-by [[:id :asc]]
                :limit    limit})))

(mu/defn subject-groups-named
  "Up to `limit` PermissionsGroups, in id order, whose name is `text`, ignoring case."
  [text  :- :string
   limit :- ms/PositiveInt]
  (t2/select [:model/PermissionsGroup :id :name :magic_group_type :is_tenant_group]
             {:where    [:= [:lower :name] (u/lower-case-en text)]
              :order-by [[:id :asc]]
              :limit    limit}))

(mu/defn destination-database
  "The `:id` and `:name` of the destination Database of the router Database `router-database-id` named
  `destination-name`, or nil."
  [router-database-id :- ::lib.schema.id/database
   destination-name   :- :string]
  (t2/select-one [:model/Database :id :name] :router_database_id router-database-id :name destination-name))
