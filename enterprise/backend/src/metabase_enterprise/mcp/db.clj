(ns ^{:instrument/args true} metabase-enterprise.mcp.db
  "Application database queries for the mcp module. Every function here is a direct Toucan 2 call with no
  additional logic, so the rest of the module never talks to `toucan2.core` itself."
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.metabot.usage-controls :as usage-controls]
   [metabase.permissions.core :as perms]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mu/defn session-log-exists?
  "Whether an McpSessionLog with `session-id` exists."
  [session-id :- :string]
  (t2/exists? :model/McpSessionLog :id session-id))

(mu/defn session-client-identity
  "The client name and version of the McpSessionLog with `session-id`, or nil."
  [session-id :- :string]
  (t2/select-one [:model/McpSessionLog :client_name :client_version] :id session-id))

(mu/defn advanced-mode? :- :boolean
  "Whether MCP tool access is set per group instead of for All Users only. That is the state in which All Users has no
  McpGroupPermission: the migration seeds one, only entering group-level mode deletes it, and leaving re-seeds it."
  []
  (not (t2/exists? :model/McpGroupPermission :group_id (u/the-id (perms/all-users-group)))))

(mu/defn seeded-group-ids :- [:sequential ms/PositiveInt]
  "The IDs of the groups the mode selected by `advanced?` enables on entry: Data Analysts in group-level mode, All
  Users and All tenant users in simple mode."
  [advanced? :- :boolean]
  (if advanced?
    [(u/the-id (perms/data-analyst-group))]
    (usage-controls/simple-mode-group-ids)))

(mu/defn visible-group-ids :- [:set ms/PositiveInt]
  "The IDs of the groups the mode selected by `advanced?` shows."
  [advanced? :- :boolean]
  (t2/select-pks-set :model/PermissionsGroup {:where (usage-controls/visible-groups-clause :id advanced?)}))

(mu/defn group-permissions-for-user
  "The McpGroupPermission rows of the groups of the User with `user-id`."
  [user-id :- ::lib.schema.id/user]
  (t2/select :model/McpGroupPermission
             {:where [:in :group_id
                      ^:allow-subquery
                      {:select [:group_id]
                       :from   [(t2/table-name :model/PermissionsGroupMembership)]
                       :where  [:= :user_id user-id]}]}))

(mu/defn all-group-ids
  "Every PermissionsGroup id, in ID order."
  []
  (t2/select-pks-vec :model/PermissionsGroup {:order-by [[:id :asc]]}))

(mu/defn all-group-permissions
  "Every McpGroupPermission row, in group order."
  []
  (t2/select :model/McpGroupPermission {:order-by [[:group_id :asc]]}))

(mu/defn hidden-group-permissions
  "The McpGroupPermission rows of the groups the mode selected by `advanced?` hides."
  [advanced? :- :boolean]
  (t2/select :model/McpGroupPermission
             {:where [:not (usage-controls/visible-groups-clause :group_id advanced?)]}))
