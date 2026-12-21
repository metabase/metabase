(ns ^{:instrument/args true} metabase-enterprise.impersonation.db
  "Application database queries for the impersonation module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions and hydration methods."
  (:require
   [malli.util :as mut]
   [metabase-enterprise.impersonation.schema :as impersonation.schema]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn impersonation
  "The ConnectionImpersonation with `impersonation-id`, or nil."
  [impersonation-id :- ms/PositiveInt]
  (t2/select-one :model/ConnectionImpersonation :id impersonation-id))

(mu/defn impersonation-for-group-and-database
  "The ConnectionImpersonation of the group with `group-id` on the Database with `database-id`, or nil."
  [group-id    :- ms/PositiveInt
   database-id :- ::lib.schema.id/database]
  (t2/select-one :model/ConnectionImpersonation :group_id group-id :db_id database-id))

(mu/defn all-impersonations
  "Every ConnectionImpersonation, in ID order."
  []
  (t2/select :model/ConnectionImpersonation {:order-by [[:id :asc]]}))

(mu/defn impersonation-exists-for-user?
  "Whether any group of the User with `user-id` has a ConnectionImpersonation."
  [user-id :- ::lib.schema.id/user]
  (t2/exists? :model/ConnectionImpersonation
              {:where [:in :group_id ^:allow-subquery
                       {:select [:group_id]
                        :from   [(t2/table-name :model/PermissionsGroupMembership)]
                        :where  [:= :user_id user-id]}]}))

(mu/defn impersonations-for-groups-and-database
  "The ConnectionImpersonations of the groups with `group-ids` on the Database with `database-id`."
  [group-ids   :- [:set ms/PositiveInt]
   database-id :- ::lib.schema.id/database]
  (app-db/select-batched #(t2/select :model/ConnectionImpersonation :group_id [:in %] :db_id database-id) group-ids))

(mu/defn impersonations-matching
  "The ConnectionImpersonations narrowed by the optional `database-id`, `group-id`, and `group-ids`, excluding the
  Database with `excluded-database-id` when given."
  [database-id           :- [:maybe ::lib.schema.id/database]
   group-id              :- [:maybe ms/PositiveInt]
   group-ids             :- [:maybe [:sequential ms/PositiveInt]]
   excluded-database-id  :- [:maybe ::lib.schema.id/database]]
  (letfn [(select-impersonations [group-ids]
            (t2/select :model/ConnectionImpersonation
                       {:where [:and
                                (when database-id [:= :db_id database-id])
                                (when group-id [:= :group_id group-id])
                                (when group-ids [:in :group_id group-ids])
                                (when excluded-database-id [:not [:= :db_id excluded-database-id]])]}))]
    (if (seq group-ids)
      (app-db/select-batched select-impersonations group-ids)
      (select-impersonations group-ids))))

(mu/defn impersonation-exists-for-database?
  "Whether the Database with `database-id` has a ConnectionImpersonation."
  [database-id :- ::lib.schema.id/database]
  (t2/exists? :model/ConnectionImpersonation :db_id database-id))

(mu/defn insert-impersonations!
  "Insert `impersonations` and return the new instances in their order."
  [impersonations :- [:sequential (mut/select-keys ::impersonation.schema/connection-impersonation.update
                                                   [:db_id :group_id :attribute])]]
  (app-db/insert-returning-instances! :model/ConnectionImpersonation impersonations))

(mu/defn impersonation-ids-for-groups-and-databases :- [:sequential ms/PositiveInt]
  "The ids of the ConnectionImpersonations of each `[group-id database-id]` pair of `pairs`, read
  `app-db/update-partition-size` pairs at a time."
  [pairs :- [:sequential [:tuple ms/PositiveInt ::lib.schema.id/database]]]
  (into []
        (mapcat (fn [batch]
                  (t2/select-pks-vec :model/ConnectionImpersonation
                                     {:where (into [:or]
                                                   (map (fn [[group-id database-id]]
                                                          [:and [:= :group_id group-id] [:= :db_id database-id]]))
                                                   batch)})))
        (partition-all app-db/update-partition-size (distinct pairs))))

(mu/defn view-data-permission-values
  "The set of database-level view-data permission values `group-ids` hold on the Database with `database-id`."
  [database-id :- ::lib.schema.id/database
   group-ids   :- [:set ms/PositiveInt]]
  (app-db/select-batched-set #(t2/select-fn-set :perm_value :model/DataPermissions
                                                {:where [:and
                                                         [:= :db_id database-id]
                                                         [:= :table_id nil]
                                                         [:= :perm_type "perms/view-data"]
                                                         [:in :group_id %]]})
                             group-ids))

(mu/defn group-ids-for-user
  "The IDs of the PermissionsGroups the User with `user-id` belongs to, or nil when `user-id` is nil (e.g. no
  current user, such as an internal or unauthenticated context)."
  [user-id :- [:maybe ::lib.schema.id/user]]
  (when user-id
    (t2/select-fn-set :group_id :model/PermissionsGroupMembership :user_id user-id)))

(mu/defn query-cache :- [:maybe ::impersonation.schema/impersonation-query-cache]
  "The ImpersonationQueryCache with the lookup key `lookup`, or nil."
  [{:keys [input_query_hash input_engine input_allow_write input_admin input_version]}
   :- ::impersonation.schema/impersonation-query-cache.lookup]
  (t2/select-one :model/ImpersonationQueryCache
                 :input_query_hash  input_query_hash
                 :input_engine      input_engine
                 :input_allow_write input_allow_write
                 :input_admin       input_admin
                 :input_version     input_version))

(mu/defn update-or-insert-query-cache! :- ms/PositiveInt
  "Update the ImpersonationQueryCache with the lookup key `lookup` to `row`, or insert `row` when there is none."
  [lookup :- ::impersonation.schema/impersonation-query-cache.lookup
   row    :- ::impersonation.schema/impersonation-query-cache.create]
  (app-db/update-or-insert! :model/ImpersonationQueryCache lookup (constantly row)))

(mu/defn outdated-query-cache-ids :- [:sequential ms/PositiveInt]
  "The ids of the ImpersonationQueryCaches cached by a Metabase version other than `version` or before `cutoff`."
  [version :- :string
   cutoff  :- (ms/InstanceOfClass java.time.OffsetDateTime)]
  (vec (t2/select-pks-vec :model/ImpersonationQueryCache {:where [:or
                                                                  [:not= :input_version version]
                                                                  [:< :created_at cutoff]]})))
