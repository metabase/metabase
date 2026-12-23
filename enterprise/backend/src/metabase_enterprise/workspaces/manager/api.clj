(ns metabase-enterprise.workspaces.manager.api
  "EE API endpoints for managing workspaces, served under `/api/ee/workspace-manager`.
   Validation and presentation only — domain logic lives in
   [[metabase-enterprise.workspaces.manager.core]] and permission predicates live on
   `:model/Workspace` and `:model/WorkspaceDatabase` (see `mi/can-read?`/`can-write?`/`can-create?`)."
  (:require
   [clojure.string :as str]
   [medley.core :as m]
   [metabase-enterprise.workspaces.manager.config :as ws.config]
   [metabase-enterprise.workspaces.manager.core :as ws]
   [metabase-enterprise.workspaces.models.workspace :as workspace]
   [metabase.api-scope.workspace-manager :as api-scope.workspace-manager]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.macros.scope :as scope]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.request.core :as request]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

;;; ----------------------------------------------- Schemas ----------------------------------------------------

(def ^:private WorkspaceStatus
  [:enum {:decode/api keyword}
   :unprovisioned :provisioning :provisioned :deprovisioning :teardown_failed :never_started])

(def ^:private WorkspaceName
  "A workspace name that fits the `workspace.name` column, a `varchar(254)`. Postgres and MySQL count that limit in
  code points and H2 in UTF-16 code units. `:max` counts UTF-16 code units, the larger count, so a name this schema
  accepts fits on each of them. The message names the unit, because a reader counts an emoji as one character."
  [:and
   ms/NonBlankString
   (mu/with-api-error-message
    [:string {:max 254}]
    (deferred-tru "value must be at most 254 UTF-16 code units; an emoji counts as two."))])

(def ^:private CreateWorkspaceParams
  [:map {:closed true}
   [:name         WorkspaceName]
   [:database_ids [:sequential {:min 1} ::lib.schema.id/database]]
   [:base_workspace_id {:optional true} [:maybe ms/PositiveInt]]])

(def ^:private UpdateWorkspaceParams
  [:map {:closed true}
   [:name {:optional true} WorkspaceName]])

(def ^:private AddWorkspaceDatabaseParams
  [:map {:closed true}
   [:database_id ::lib.schema.id/database]])

(def ^:private ChangeWorkspaceSchemasParams
  [:map {:closed true}
   [:database_id ::lib.schema.id/database]
   [:add    {:optional true} [:sequential ms/NonBlankString]]
   [:remove {:optional true} [:sequential ms/NonBlankString]]])

(def ^:private WorkspaceDatabaseResponse
  [:map {:closed true}
   [:database_id      ::lib.schema.id/database]
   [:input_schemas    [:sequential ms/NonBlankString]]
   [:output_namespace :string]
   [:status           WorkspaceStatus]
   [:database         {:optional true} [:maybe :map]]])

(def ^:private CreatorResponse
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:first_name  [:maybe :string]]
   [:last_name   [:maybe :string]]
   [:email       ms/NonBlankString]
   [:common_name {:optional true} [:maybe :string]]])

(def ^:private DateTimeWithTimeZone
  "An instant with explicit time-zone info. `Timestamp` would be ambiguous --
   `TIMESTAMP` in most SQL databases is short for `TIMESTAMP WITHOUT TIME ZONE`."
  [:or
   (ms/InstanceOfClass java.time.OffsetDateTime)
   (ms/InstanceOfClass java.time.ZonedDateTime)])

(def ^:private WorkspaceResponse
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:name        ms/NonBlankString]
   [:creator     [:maybe CreatorResponse]]
   [:base_workspace_id [:maybe ms/PositiveInt]]
   [:created_at  DateTimeWithTimeZone]
   [:updated_at  DateTimeWithTimeZone]
   ;; Both the list and GET /:id endpoints hydrate `:databases`; it stays
   ;; optional so clients treat a missing array as `[]`.
   [:databases   {:optional true} [:sequential WorkspaceDatabaseResponse]]])

;;; -------------------------------------------- Presentation --------------------------------------------------

(defn- present-workspace-database [wsd]
  (-> wsd
      (select-keys [:database_id :input_schemas :output_namespace :status :database])
      ;; never expose connection credentials
      (m/update-existing :database #(some-> % (dissoc :details)))))

(defn- present-creator [creator]
  (when creator
    (select-keys creator [:id :first_name :last_name :email :common_name])))

(defn- present-workspace [workspace]
  (some-> workspace
          (select-keys [:id :name :creator :base_workspace_id :created_at :updated_at :databases])
          (update :creator present-creator)
          (m/update-existing :databases #(mapv present-workspace-database %))))

;;; ---------------------------------------------- Endpoints ---------------------------------------------------

(api.macros/defendpoint :get "/" :- [:sequential WorkspaceResponse]
  "List all Workspaces that this instance made. The ones that its remote sync worktrees use are not listed."
  {:scope api-scope.workspace-manager/workspace-manager}
  []
  (api/check-superuser)
  (into [] (map present-workspace) (mi/readable (ws/list-workspaces))))

(api.macros/defendpoint :get "/:id" :- WorkspaceResponse
  "Get a single Workspace by id."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (api/read-check :model/Workspace id)
  (present-workspace (api/check-404 (ws/get-workspace id))))

(defn- request-idempotency-key
  "The request's `Idempotency-Key` header, or nil when absent. 400 unless it is 1 to
   255 characters, not blank, with no leading or trailing whitespace. A MySQL app DB
   ignores trailing spaces when it compares keys, so `\"k\"` and `\"k \"` would be
   one key."
  [request]
  (when-let [k (get-in request [:headers "idempotency-key"])]
    (api/check-400 (and (not (str/blank? k)) (= k (str/trim k)) (<= (count k) 255))
                   "Idempotency-Key must be 1 to 255 characters, not blank, with no leading or trailing whitespace")
    k))

(api.macros/defendpoint :post "/" :- WorkspaceResponse
  "Create a new Workspace attached to the given databases (each must be eligible
   for workspaces) and provision it (blocking). A failed provisioning is an error,
   never a 200: the database's status code, or 500, with `message` and
   `cleanup_required`, true when the workspace was kept and must be deleted to
   finish the teardown.

   `base_workspace_id` names another workspace of the current user that the new one
   builds on. It must have every one of the databases and build on no other workspace
   itself (400 otherwise). The warehouse logins of each of the two can read the output
   schemas of the other. This includes tables made later. The base cannot be deleted
   while a workspace builds on it.

   Send an `Idempotency-Key` header to make the request safe to retry. The key must be
   1 to 255 characters, not blank, with no leading or trailing whitespace; otherwise
   400. Keys are compared exactly, letter case included. When the current user
   already has a workspace with that key, nothing is provisioned. The response is
   that workspace (200); 409 with error code `workspace_busy` while a create or
   delete of that workspace is still running; or 500 with `workspace_id` and `cleanup_required` when
   that workspace has no databases or one that is not `provisioned`: its create
   failed or stopped, or a later delete failed. Delete the workspace, then create
   again with a new key. A create that failed and deleted its workspace frees its
   key. The body of a retry is not compared with the original, so send a key again
   only to retry the same intended workspace.

   A body with `input_schemas` is a 400: create grants every schema with synced
   tables, and `POST /:id/schemas` narrows the workspace after it."
  {:scope api-scope.workspace-manager/workspace-manager}
  [_route-params _query-params params :- CreateWorkspaceParams request]
  (api/create-check :model/Workspace params)
  ;; decoding drops undeclared keys; a client that sends this one expects a narrow workspace
  (api/check-400 (not (contains? (:body request) :input_schemas))
                 "Create does not take input_schemas: it grants every schema with synced tables. Remove schemas with POST /:id/schemas after the create.")
  (present-workspace
   (ws/create-workspace!
    (assoc params
           :creator_id      api/*current-user-id*
           :idempotency_key (request-idempotency-key request)))))

(api.macros/defendpoint :put "/:id" :- WorkspaceResponse
  "Update a workspace's name."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   params :- UpdateWorkspaceParams]
  (api/write-check :model/Workspace id)
  (when (:name params)
    (workspace/update-workspace! id {:name (:name params)}))
  (present-workspace (api/check-404 (ws/get-workspace id))))

(api.macros/defendpoint :post "/:id/schemas" :- WorkspaceResponse
  "Add the schemas `add` to the input schemas of the workspace's database `database_id`, and remove the schemas
  `remove` (blocking). The workspace user gets read access on each schema added and loses it on each schema removed.
  The response is the workspace with the new `input_schemas`, and `GET /:id/config` reflects them.

  An added schema must have tables that Metabase has synced from the database, as at create, and must not be a
  workspace output schema (`mb__isolation_*`). A schema created since the last sync needs a sync first
  (`POST /api/database/:id/sync_schema`), and an empty schema cannot be added. Each schema in `add` is granted, and
  each in `remove` revoked, also when `input_schemas` already says so, so a repeat does no harm. A repeat of a remove
  that was applied is a 400 once its schema has no synced tables.

  The request takes one query parameter, `dry_run`, and its body no key but `database_id`, `add` and `remove`.
  `dry_run=true` makes every check below that needs no warehouse, changes nothing, and answers with the workspace as
  the change would leave it, or with the refusal. Only the real request gives the refusals of the warehouse call: the
  400 of a driver that cannot remove input schemas, the ClickHouse 409 `workspace_schema_in_use`, the plain-text 409
  for a warehouse lock and the 412. A dry run takes no lock either, so it never gives the 409 for another change of
  this database. A dry run that answers 200 does not promise that the change succeeds. `dry_run=false`, or no query parameter, is the
  change.

  Refusals:
  - 400 for any of these:
    - the database is a router or a destination of database routing;
    - an add, when the database is no longer eligible for workspaces (with only the `database-enable-workspaces`
      setting off, a remove still works);
    - a schema in both lists;
    - an added schema that the warehouse may resolve to a workspace output schema, or that has no synced tables;
    - a removed schema that `input_schemas` does not name and that has no synced tables, such as a misspelled name;
    - a removed schema that the warehouse may resolve to the workspace's output schema;
    - a change that leaves no schema on a driver with schemas;
    - a query parameter other than `dry_run=true` or `dry_run=false`, such as a misspelled `dry_run`, or a body key
      other than the three above;
    - a remove on a driver that cannot remove input schemas.
  - 404 when the workspace does not exist or does not have the database, also when a delete removed the workspace
    during the change.
  - 409 `workspace_busy` while a create, a delete, or an add or remove of a database is running on the workspace, by
    the rule DELETE uses, or while another change of this database is running.
  - 409 `workspace_database_not_provisioned` when the database is in any other status but `provisioned`, a row that
    a crashed create left behind included. Remove the database and add it again, or delete the workspace.
  - On ClickHouse, for a request with a `remove`: 409 `workspace_schema_in_use`, with the views under `views`, while
    the workspace's output database holds any materialized view. An ordinary materialized view runs inside INSERTs
    into its source table, and a refreshable one on its schedule; either may read a schema to remove through a join
    or a subquery. Only the workspace user, logged in with the workspace's config file, or a warehouse administrator
    can drop the views. When the views were there before the revoke, nothing is revoked; when one was made during it,
    the grants the revoke took are granted back first, and a failure of that grant-back is a 500 that lists what it
    could not restore. A materialized view outside the output database, made by an administrator with the workspace
    user as definer, is not checked.
  - 409 with a plain-text body when a statement waits 30 s for a lock that another session holds: on Postgres and SQL
    Server, from the revoke or the grant. When it comes from a grant, the revoke before it stays. On Postgres the
    timed-out revoke or grant is rolled back. On SQL Server only the statement that timed out failed: the other
    revokes or grants ran and stay, so after a grant's timeout the workspace user may read added schemas that
    `input_schemas` does not list until a repeat succeeds.
  - 412 when the workspace user can still read a removed schema after the revoke. On Postgres and SQL Server the
    message names each grantor and the statement it must run; on Redshift it lists the statements, and on ClickHouse
    the grants. On SQL Server it also reports, and does not revoke, CONTROL on the whole database and CONTROL or
    IMPERSONATE on a database user or role. On Postgres the whole revoke is rolled back; on the other engines the
    schema's own grants are already revoked. Either way `input_schemas` still names the schema: revoke what the message
    names and repeat the request, or send the schema in `add` to keep it.

  A request that fails leaves `input_schemas` unchanged, except that when the revoke succeeds and a grant then fails,
  `input_schemas` drops the removed schemas, unless that would leave none. The warehouse may already have revoked or
  granted part of the change: a failed revoke on Redshift, ClickHouse or SQL Server keeps the revokes that ran. On
  ClickHouse, a remove that stopped between its revoke and its grant-back can leave INSERTs into the source tables of
  the workspace's definer views failing; an add of the schema restores them. Repeat the request once the cause is
  fixed: that brings the workspace user's access back in line with `input_schemas`. First read the workspace, and
  leave out the removes that `input_schemas` no longer names, unless their schemas still have synced tables.

  A remove guarantees that no permission granted to the workspace user itself reads the schema. It does not take away
  what the user reads through PUBLIC, through a role it is a member of, through a server-level permission of its login
  (SQL Server), through an object it owns, or through a view or routine in a schema it keeps; grant does not police
  those either. Nor does it take away a permission that lets the user give itself access, such as ALTER on a role or
  on the database on SQL Server. Catalog metadata stays readable, such as a table's size and live row count on
  Postgres."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   params :- ChangeWorkspaceSchemasParams
   request]
  (api/write-check :model/Workspace id)
  ;; from the raw request: decoding drops undeclared keys, and the paging middleware takes `limit` and `offset` out of
  ;; it. A request that misspells dry_run or a list must change nothing.
  (let [query-params (:query-params request)
        dry-run      (get query-params "dry_run")]
    (api/check-400 (and (not (request/paged?))
                        (empty? (dissoc query-params "dry_run"))
                        (contains? #{nil "true" "false"} dry-run))
                   "This endpoint takes one query parameter, dry_run, set to true or false. Nothing was changed.")
    (api/check-no-dropped-entries (:body request) params)
    (present-workspace (if (= "true" dry-run)
                         (ws/dry-run-change-workspace-schemas id params)
                         (ws/change-workspace-schemas! id params)))))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a Workspace: tear down each database's warehouse isolation (blocking),
  then delete the workspace. 409 (error code `workspace_busy`) while a create or
  deprovision is running on any of its databases, meaning a row is
  `:provisioning` or `:deprovisioning` and any row of the workspace was last
  updated within the last 15 minutes. Once every row is older, such a row is
  treated as left by a crashed instance and is torn down. A DELETE sets every
  database `deprovisioning` before its first warehouse call, so a second DELETE
  and the config download answer 409 while it runs. A DELETE that answers 409
  changes nothing, unless it cannot set back a database it had already marked:
  that database then counts as busy for 15 minutes. A `never_started` row is
  deleted without a warehouse teardown: a create that failed before that
  database's provisioning started left it, so the warehouse has nothing of its.
  A row whose teardown succeeds is deleted. A row whose teardown fails is kept,
  the workspace is kept with it, and the combined failure is the error, so the delete can be retried. Only a failure of the
  warehouse teardown itself marks the row `teardown_failed`. A failure before the
  warehouse call (a lock timeout, a failed connection lookup) leaves the row's
  status as it was, and the next DELETE retries it. After a successful warehouse
  teardown, a failed row delete also restores the row's
  previous status, so a `provisioned` row can then name dropped objects until the
  DELETE is retried. 204 on success, no response body.

  409 (error code `workspace_is_base`, with the `workspace_ids`), changing nothing,
  while other workspaces build on it. Such a workspace counts until its own DELETE
  has succeeded.

  `force=true` deletes `teardown_failed` rows without a warehouse teardown and
  logs at WARN the identifiers of what may remain. It does so after the busy
  check, so a 409 deletes nothing. Use it only when the warehouse is gone for
  good. Other rows are torn down as without `force`."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   {:keys [force]} :- [:map {:closed true} [:force {:default false} ms/BooleanValue]]]
  (api/write-check :model/Workspace id)
  (when force
    (ws/abandon-teardown-failed-databases! id))
  (ws/delete-workspace! id)
  nil)

;;; ---------------------------------------- Add and remove a database ---------------------------------------------

(api.macros/defendpoint :post "/:id/database" :- WorkspaceResponse
  "Attach one database to an existing Workspace and provision it (blocking). The
  response is the workspace, as `GET /:id` answers it. The workspace's other
  databases keep their output namespaces and their credentials.

  The request is safe to retry. When the workspace already has the database and
  it is `provisioned`, nothing is provisioned and the response is the workspace
  (200), also when the database is no longer eligible for workspaces. When it
  has the database in another status, 409 with error code
  `workspace_database_not_provisioned`: remove the database, then add it again.

  A database the workspace does not have must be eligible for workspaces and
  have synced schemas, as for a create (400). 409 with error code
  `workspace_has_no_databases` for a workspace with no databases: its create or
  a delete of it failed or is still running, so delete the workspace.

  409 (error code `workspace_busy`, nothing changed) while a create, add, remove
  or delete is running on any of the workspace's databases: a database is
  `unprovisioned`, `provisioning` or `deprovisioning`, and any database of the
  workspace was last updated within the last 15 minutes.

  A failed provisioning is an error, never a 200: the database's status code, or
  500, with `message` and `cleanup_required`. With `cleanup_required` false, the
  new database was removed again and the workspace is as it was before the
  request, so the config download still works; send the request again to retry.
  With `cleanup_required` true, the teardown of what the failed provisioning made
  also failed: the database stays on the workspace as `teardown_failed`, and the
  config download answers 409 until `DELETE /:id/database/:database-id` removes
  it."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   {:keys [database_id]} :- AddWorkspaceDatabaseParams]
  (api/write-check :model/Workspace id)
  (present-workspace (ws/add-workspace-database! id database_id)))

(api.macros/defendpoint :delete "/:id/database/:database-id" :- :nil
  "Remove one database from a Workspace: tear down its warehouse isolation
  (blocking), then delete it from the workspace. The workspace's other databases
  are not touched. 204 on success, no response body.

  404 when the workspace does not have the database. 409 with error code
  `workspace_last_database` for the only database of a workspace: a workspace
  with no databases has no config, so delete the workspace instead. 409 (error
  code `workspace_busy`, nothing changed) while a create, add, remove or delete
  is running on any of the workspace's databases, as for `POST /:id/database`.

  A database in any status can be removed. A `never_started` database is deleted
  without a warehouse teardown. When the teardown fails, the database is kept and
  the failure is the error, so the request can be retried. Only a failure of the
  warehouse teardown itself marks the database `teardown_failed`; a failure
  before the warehouse call leaves its status as it was. When the warehouse is
  gone for good, `DELETE /:id?force=true` deletes the workspace with its
  `teardown_failed` databases."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id database-id]} :- [:map {:closed true}
                                [:id          ms/PositiveInt]
                                [:database-id ::lib.schema.id/database]]]
  (api/write-check :model/Workspace id)
  (ws/remove-workspace-database! id database-id)
  nil)

;;; ------------------------------------------- Config download --------------------------------------------------

(api.macros/defendpoint :get "/:id/config"
  :- [:map {:closed true}
      [:status  [:= 200]]
      [:headers [:map-of :string :string]]
      [:body    :string]]
  "Download the workspace's developer-instance config as a YAML file. 409 if any
  of the workspace's databases is not `:provisioned`. The body does not say which
  status; read `GET /:id`. Retry while a database is `provisioning` or
  `deprovisioning`. In any other status, waiting does not clear the 409; remove
  that database (`DELETE /:id/database/:database-id`) or delete the workspace.
  422 if a database's connection settings need an admin to fix them, if any
  emitted value contains `{{` or `[[`, or if the workspace has no databases;
  retrying does not help.
  A scoped credential (an `mb:workspace-manager` API key or token) gets 422 when any
  of the workspace's databases uses an SSH tunnel, because the config would need the
  parent's tunnel secrets; an unscoped admin credential gets them."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]
   _query-params
   _body
   {:keys [token-scopes]}]
  (api/write-check :model/Workspace id)
  (let [config (api/check-404 (ws.config/build-workspace-config id))]
    (when (and (seq token-scopes) (not (contains? token-scopes ::scope/unrestricted)))
      (ws.config/check-no-tunnelled-databases id))
    {:status  200
     :headers {"Content-Type"        "application/x-yaml"
               "Content-Disposition" "attachment; filename=\"config.yml\""}
     :body    (ws.config/config->yaml config)}))

(api.macros/defendpoint :get "/:id/worktree-workspace"
  :- [:map {:closed true}
      [:databases [:sequential
                   [:map {:closed true}
                    [:name             ms/NonBlankString]
                    [:engine           :keyword]
                    [:output_namespace ms/NonBlankString]
                    [:input_schemas    [:sequential ms/NonBlankString]]
                    [:details          :map]]]]]
  "What gives the workspace to a remote sync worktree, of this instance or of another: send the response as it is to
  `PUT /api/ee/remote-sync/worktree/:id/workspace` there. It has the workspace's own logins, and nothing of the
  connections of this instance. 409 and 422 as for `GET /:id/config` when a database of the workspace is not
  `:provisioned`, or when it has none."
  {:scope api-scope.workspace-manager/workspace-manager}
  [{:keys [id]} :- [:map {:closed true} [:id ms/PositiveInt]]]
  (api/write-check :model/Workspace id)
  (api/check-404 (ws.config/worktree-workspace id)))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/workspace-manager` routes. Authenticated."
  (api.macros/ns-handler *ns* +auth))
