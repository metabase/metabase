(ns metabase-enterprise.workspaces.core
  "The workspace that the current remote sync worktree uses: where the transforms of each Database write, and the login
  that the worktree connects with. [[metabase-enterprise.workspaces.manager.core]] makes workspaces."
  (:require
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.login :as ws.login]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(defenterprise workspace-database-exists?
  "EE impl: whether any WorkspaceDatabase row references the Database with `database-id`.
   Deliberately ungated on premium features: rows outlive a lapsed token, and their teardown
   still connects to the database."
  :feature :none
  [database-id]
  (ws.db/database-has-workspace-databases? database-id))

(mr/def ::database-workspace
  "What the workspace of a worktree holds for one Database: the schema that its transforms write to, and the login that
  the worktree connects with."
  [:map {:closed true}
   [:schema ms/NonBlankString]
   [:login  :map]])

(mu/defn current-workspace :- [:maybe [:map-of ::lib.schema.id/database ::database-workspace]]
  "The workspace of the worktree this thread works in, as a [[::database-workspace]] for each of its Databases by id,
  empty when the worktree has no workspace. Nil outside a [[app-db/workspace-worktree?]], where transforms write their
  own targets."
  []
  (when (app-db/workspace-worktree?)
    (into {}
          (map (fn [{:keys [database_id output_namespace database_details]}]
                 [database_id {:schema output_namespace, :login database_details}]))
          (ws.db/worktree-workspace-databases (app-db/worktree-id)))))

(mu/defn database-workspace :- [:maybe ::database-workspace]
  "What the [[current-workspace]] holds for the Database with `db-id`, or nil when it has nothing for it."
  [db-id :- ::lib.schema.id/database]
  (get (current-workspace) db-id))

(defenterprise worktree-workspace-details
  "EE impl: the details of `database` with the login of the workspace of the worktree this thread works in, or nil when
  the worktree has no workspace for it. Throws a 400 when the Database's additional JDBC options set a login, since the
  connection would use that one instead, and when `database` is a routing destination of a Database that the worktree
  has a workspace for, since the workspace's login is one of the router. Deliberately ungated on premium features: a
  token expiry must not give the worktree the Database's own login."
  :feature :none
  [{:keys [details router-database-id] :as database}]
  (when (some-> router-database-id database-workspace)
    (throw (ex-info (tru "This worktree has a workspace for a database that uses database routing, so it cannot connect to the destination databases.")
                    {:status-code 400, :database-id (:id database)})))
  (when-let [{:keys [login]} (database-workspace (:id database))]
    (when-let [option (ws.login/additional-options-login details)]
      (throw (ex-info (tru "The database {0} sets {1} in its additional JDBC connection options, so a worktree cannot connect with the login of its workspace. Remove it from the connection settings of the database."
                           (pr-str (:name database)) option)
                      {:status-code 400, :database-id (:id database)})))
    (ws.login/login-details details login)))

(def ^:private h2-password-pattern
  "The value of the `PASSWORD` option of an H2 connection string, where the H2 driver puts the password of the user of
  a workspace."
  #"(?i)(?:^|;)PASSWORD=([^;]*)")

(mu/defn isolation-passwords :- [:vector :string]
  "The password of the isolated database user of each WorkspaceDatabase: Metabase makes it, creates the user in the
  warehouse with it, and connects with it. An H2 database holds it in the `PASSWORD` option of its connection string.
  The details of a row that cannot be read, for example because they do not decrypt, are left out, so one bad row does
  not stop the read of the others. It does not check the current user."
  []
  (into []
        (keep (fn [{:keys [id database_details]}]
                (try
                  (let [decode                            (:out workspace-database/database-details-transform)
                        {:keys [password db] :as details} (some-> database_details decode)]
                    (when (map? details)
                      (cond
                        (string? password) password
                        (string? db)       (second (re-find h2-password-pattern db)))))
                  (catch Throwable e
                    ;; debug: the doctor reads each row on each tool call, and a warning would show again in each
                    ;; `read_logs` output
                    (log/debugf e "Cannot read the database details of WorkspaceDatabase %d" id)
                    nil))))
        (ws.db/workspace-databases-with-details)))
