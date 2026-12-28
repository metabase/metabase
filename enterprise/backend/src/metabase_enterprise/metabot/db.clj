(ns ^{:instrument/args true} metabase-enterprise.metabot.db
  "Application database queries for the metabot module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module only touches `toucan2.core` for model definitions, hydration methods, and transactions."
  (:require
   [metabase-enterprise.metabot.schema :as metabot-ee.schema]
   [metabase.app-db.core :as mdb]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.metabot.usage-controls :as usage-controls]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn all-groups
  "Every PermissionsGroup, in ID order."
  []
  (t2/select :model/PermissionsGroup {:order-by [[:id :asc]]}))

(mu/defn all-stored-permissions
  "Every MetabotPermissions row, ordered by group and permission type."
  []
  (t2/select :model/MetabotPermissions {:order-by [[:group_id :asc] [:perm_type :asc]]}))

(mu/defn visible-permissions-for-user
  "The MetabotPermissions rows of the groups of the User with `user-id` that the mode selected by `advanced?` shows."
  [user-id   :- ::lib.schema.id/user
   advanced? :- :boolean]
  (t2/select :model/MetabotPermissions
             {:where [:and
                      [:in :group_id
                       ^:allow-subquery
                       {:select [:group_id]
                        :from   [(t2/table-name :model/PermissionsGroupMembership)]
                        :where  [:= :user_id user-id]}]
                      (usage-controls/visible-groups-clause :group_id advanced?)]}))

(mu/defn permissions-of-groups :- [:sequential ::metabot-ee.schema/metabot-permissions]
  "The MetabotPermissions rows of the groups with `group-ids`."
  [group-ids :- [:sequential ms/PositiveInt]]
  (mdb/select-batched #(t2/select :model/MetabotPermissions :group_id [:in %]) group-ids))

(mu/defn update-permission-values!
  "Apply `updates`, each the `:id` of a MetabotPermissions row and its new `:perm_value`, one statement per value and
  partition of rows."
  [updates :- [:sequential [:map {:closed true}
                            [:id ms/PositiveInt]
                            [:perm_value ::metabot-ee.schema/metabot-permissions.perm-value]]]]
  (mdb/update-grouped! :model/MetabotPermissions updates))

(mu/defn insert-permissions!
  "Insert the MetabotPermissions `rows`."
  [rows :- [:sequential ::metabot-ee.schema/metabot-permissions.update]]
  (t2/insert! :model/MetabotPermissions rows))

(mu/defn delete-hidden-group-permissions!
  "Delete the MetabotPermissions rows of the groups the mode selected by `advanced?` hides."
  [advanced? :- :boolean]
  (t2/delete! :model/MetabotPermissions
              {:where [:not (usage-controls/visible-groups-clause :group_id advanced?)]}))

(mu/defn group-limits
  "Every MetabotGroupLimit, in group order."
  []
  (t2/select :model/MetabotGroupLimit {:order-by [[:group_id :asc]]}))

(mu/defn group-limit
  "The MetabotGroupLimit of the group with `group-id`, or nil."
  [group-id :- ms/PositiveInt]
  (t2/select-one :model/MetabotGroupLimit :group_id group-id))

(mu/defn max-usage-for-user
  "The `:max_usage` row holding the largest group limit of the User with `user-id`, or nil if any of their groups
  is unlimited."
  [user-id :- ::lib.schema.id/user]
  (t2/query-one {:select    [[[:case
                               [:= [[:count :*]] [[:count :gl.max_usage]]]
                               [[:max :gl.max_usage]]]
                              :max_usage]]
                 :from      [[(t2/table-name :model/PermissionsGroupMembership) :pgm]]
                 :left-join [[(t2/table-name :model/MetabotGroupLimit) :gl] [:= :pgm.group_id :gl.group_id]]
                 :where     [:= :pgm.user_id user-id]}))

(mu/defn insert-group-limit!
  "Insert the MetabotGroupLimit `row`."
  [row :- [:map {:closed true}
           [:id        {:optional true} ms/PositiveInt]
           [:group_id  {:optional true} [:maybe ms/PositiveInt]]
           [:max_usage {:optional true} ::metabot-ee.schema/metabot-limit.max-usage]]]
  (t2/insert! :model/MetabotGroupLimit row))

(mu/defn update-group-limit!
  "Set the maximum usage of the MetabotGroupLimit with `limit-id`."
  [limit-id  :- ms/PositiveInt
   max-usage :- ::metabot-ee.schema/metabot-limit.max-usage]
  (t2/update! :model/MetabotGroupLimit :id limit-id {:max_usage max-usage}))

(mu/defn delete-group-limit!
  "Delete the MetabotGroupLimit of the group with `group-id`."
  [group-id :- ms/PositiveInt]
  (t2/delete! :model/MetabotGroupLimit :group_id group-id))

(mu/defn instance-limit
  "The MetabotInstanceLimit of the Tenant with `tenant-id` (nil for the instance-wide limit), or nil."
  [tenant-id :- [:maybe ms/PositiveInt]]
  (t2/select-one :model/MetabotInstanceLimit :tenant_id tenant-id))

(mu/defn tenant-limits
  "The MetabotInstanceLimits of tenants, ordered by tenant."
  []
  (t2/select :model/MetabotInstanceLimit :tenant_id [:not= nil] {:order-by [[:tenant_id :asc]]}))

(mu/defn insert-instance-limit!
  "Insert the MetabotInstanceLimit `row`."
  [row :- [:map {:closed true}
           [:id        {:optional true} ms/PositiveInt]
           [:tenant_id {:optional true} [:maybe ms/PositiveInt]]
           [:max_usage {:optional true} ::metabot-ee.schema/metabot-limit.max-usage]]]
  (t2/insert! :model/MetabotInstanceLimit row))

(mu/defn update-instance-limit!
  "Set the maximum usage of the MetabotInstanceLimit with `limit-id`."
  [limit-id  :- ms/PositiveInt
   max-usage :- ::metabot-ee.schema/metabot-limit.max-usage]
  (t2/update! :model/MetabotInstanceLimit :id limit-id {:max_usage max-usage}))

(mu/defn delete-instance-limit!
  "Delete the MetabotInstanceLimit of the Tenant with `tenant-id`."
  [tenant-id :- [:maybe ms/PositiveInt]]
  (t2/delete! :model/MetabotInstanceLimit :tenant_id tenant-id))

(mu/defn all-tenant-settings
  "Every MetabotTenantSettings, ordered by tenant."
  []
  (t2/select :model/MetabotTenantSettings {:order-by [[:tenant_id :asc]]}))

(mu/defn tenant-settings
  "The MetabotTenantSettings of the Tenant with `tenant-id`, or nil."
  [tenant-id :- ms/PositiveInt]
  (t2/select-one :model/MetabotTenantSettings :tenant_id tenant-id))

(mu/defn upsert-tenant-settings!
  "Set the columns in `settings` on the MetabotTenantSettings of the Tenant with `tenant-id`, inserting it if there is
  none."
  [tenant-id :- ms/PositiveInt
   settings  :- ::metabot-ee.schema/metabot-tenant-settings.update]
  (mdb/update-or-insert! :model/MetabotTenantSettings {:tenant_id tenant-id} (constantly settings)))

(defn- usage-window-expr
  [period-start user-id tenant-id]
  [:and
   [:>= :created_at period-start]
   (when user-id [:= :user_id user-id])
   (when tenant-id [:= :tenant_id tenant-id])])

(mu/defn usage-token-sum
  "The `:sum` row of tokens logged since `period-start`, narrowed by the optional `user-id` and `tenant-id`.
  Tokens read from the provider prompt cache do not count, and tokens written to it do."
  [period-start :- ms/TemporalInstant
   user-id      :- [:maybe ::lib.schema.id/user]
   tenant-id    :- [:maybe ms/PositiveInt]]
  ;; An agent loop reads the same conversation prefix from the cache on every call, so counting cache reads would
  ;; make the sum grow with the number of calls rather than with the work done.
  (t2/query-one {:select [[[:sum [:- :total_tokens [:coalesce :cache_read_tokens 0]]] :sum]]
                 :from   [(t2/table-name :model/AiUsageLog)]
                 :where  (usage-window-expr period-start user-id tenant-id)}))

(mu/defn usage-message-count
  "The `:cnt` row of messages sent since `period-start`, narrowed by the optional `user-id` and `tenant-id`.

  A message is one agent loop. The LLM calls of a loop log one `ai_usage_log` row each, under the loop's
  `request_id`, so the count is the number of distinct ids among the rows from `sources`. The loop that asks,
  `request-id`, is left out, so a turn's earlier calls do not count against its later ones; nil leaves every loop
  in. Rows without a `request_id` do not count."
  [period-start :- ms/TemporalInstant
   sources      :- [:set :string]
   request-id   :- [:maybe :string]
   user-id      :- [:maybe ::lib.schema.id/user]
   tenant-id    :- [:maybe ms/PositiveInt]]
  (t2/query-one {:select [[[:count [:distinct :request_id]] :cnt]]
                 :from   [(t2/table-name :model/AiUsageLog)]
                 :where  (cond-> (usage-window-expr period-start user-id tenant-id)
                           (seq sources) (conj [:in :source sources])
                           request-id    (conj [:not= :request_id request-id]))}))
