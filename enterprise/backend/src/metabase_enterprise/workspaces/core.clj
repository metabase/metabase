(ns metabase-enterprise.workspaces.core
  "Programmatic API for workspaces.

   Three operational surfaces share this namespace:

   - **Manager-side state.** Workspaces and their per-database configs live in the
     `:model/Workspace` and `:model/WorkspaceDatabase` rows. Mutations go through
     [[create-workspace!]], [[add-workspace-database!]], [[remove-workspace-database!]]
     and [[delete-workspace!]]. Provisioning operations are synchronous — the caller
     waits until the warehouse work completes.

   - **Instance-side state.** An instance is a workspace when its `workspaces-enabled`
     setting is on. Each database's database-local `database-workspace-schema` setting
     names the schema its transforms write to. `workspaces-enabled` is set through the
     settings API, `MB_WORKSPACES_ENABLED` or `config.yml`; `database-workspace-schema`
     through `PUT /api/database/:id` or `config.yml`. `POST /current` sets both. While
     `MB_WORKSPACES_ENABLED` is set, `PUT /api/database/:id` and `POST /current` refuse to
     change `database-workspace-schema`. The
     `config.yml` `:workspace` section (`metabase-enterprise.advanced-config.file.workspace`)
     sets both from the format that came before these settings.

   - **Worktree-side state.** A remote sync worktree other than the default one has a workspace
     for each Database it has a `:model/WorkspaceInstanceDatabase` row for. In such a worktree,
     `POST /current` writes those rows, and neither setting.

   Workspace-aware code (transform target rewriting, table-remapping QP middleware) reads the
   state of the instance and that of the worktree via [[workspace-mode?]] / [[db-workspace-namespace]].

   Per-database lifecycle for the manager-side rows. A create inserts every row
   `provisioning`, and so does an add of one database to an existing workspace.
   A remove of one database treats its row as a delete treats every row. Each
   status, what it means, and what leaves it:

   - `provisioning`: a create has not finished the row. A successful provisioning
     sets it `provisioned`. A failed provisioning sets it `unprovisioned`, or
     deletes the row when the driver reports that it left nothing in the
     warehouse to tear down. A failed create's cleanup deletes a row whose
     provisioning never started, or sets it `never_started` when that delete
     fails.
   - `provisioned`: the warehouse isolation exists. A delete sets the row
     `deprovisioning`. A failed create's cleanup tears the row down: the row is
     deleted, or set `teardown_failed` when the cleanup fails.
   - `unprovisioned`: provisioning failed, and warehouse objects may remain. A
     delete and a failed create's cleanup treat the row as they treat a
     `provisioned` row.
   - `deprovisioning`: a delete is tearing the row down. The row is deleted when
     the teardown succeeds. It is set `teardown_failed` when the warehouse
     teardown fails. It is set back to its previous status when the failure
     comes before the warehouse call, or after a warehouse teardown that
     succeeded.
   - `teardown_failed`: a teardown failed, and warehouse objects may remain. A
     delete sets the row `deprovisioning` and tears it down again.
     [[abandon-teardown-failed-databases!]] deletes the row with no warehouse
     teardown.
   - `never_started`: a failed create could not delete the row, and its
     provisioning never started. A delete removes the row with no warehouse
     teardown, and does not set it `deprovisioning`.

   A delete also takes over a `provisioning` or `deprovisioning` row once every
   row of the workspace is older than [[in-flight-stale-after]]: it sets the row
   `deprovisioning` and tears it down.

   Deleting a workspace tears down each of its databases, except while a create
   or deprovision is running (409). Only a failure of the warehouse teardown itself
   leaves the row `teardown_failed`: warehouse objects may remain, the row keeps
   blocking deletion of its Database, and a retried delete tears it down again. A
   failure before the warehouse call (a lock timeout, a failed connection lookup)
   leaves the row's status as it was, and the next delete retries it.

   A failed create marks a row whose provisioning never started, and that it could
   not delete, `never_started`. The warehouse has nothing of such a row, so a delete
   removes it without a warehouse teardown."
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.models.workspace :as workspace]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase-enterprise.workspaces.models.workspace-instance-database :as workspace-instance-database]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase-enterprise.workspaces.settings :as ws.settings]
   [metabase.app-db.cluster-lock :as cluster-lock]
   [metabase.app-db.core :as app-db]
   [metabase.app-db.sql-errors :as sql-errors]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.settings.core :as setting]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouses.core :as warehouses]
   [metabase.warehouses.models.database :as database]
   [metabase.warehouses.schema :as warehouses.schema]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn engine-namespace-positions
  "Return `{:db ?, :schema ?}` — the values that should populate the `:db` and
   `:schema` AST slots for a Table row in `database`. `table` is optional; pass
   it when you want the schema position derived from the Table's `:schema`
   column (the normal `spec-for-table` case). Pass nil for `table` when you only
   need the `:db` slot (workspace `output_namespace` expansion, GRANT emission).

   `nil` for either slot means \"this driver doesn't emit this AST level.\"
   Empty-string sentinel coercion happens at the storage boundary, not here.

   Driven by [[metabase.driver.sql/table-qualification-style]] +
   [[metabase.driver.sql/db-slot-value]] -- third-party drivers participate by
   implementing those rather than getting a new case branch here."
  ([database]       (engine-namespace-positions database nil))
  ([database table]
   (case (driver.sql/table-qualification-style (:engine database))
     :table-qualification-style/table
     {:db nil
      :schema nil}

     :table-qualification-style/schema-table
     {:db nil
      :schema (:schema table)}

     :table-qualification-style/db-table
     {:db (driver.sql/db-slot-value (:engine database) database)
      :schema nil}

     :table-qualification-style/db-schema-table
     {:db (driver.sql/db-slot-value (:engine database) database)
      :schema (:schema table)})))

(defn expand-output-namespace
  "Expand a driver-opaque `output-namespace` string into the `{:db ?, :schema ?}`
   namespace map QP middleware, transform_hooks, and table_remapping consume.

   For 3-slot drivers (SQL Server, BigQuery) the `:db` slot is filled from
   `Database.details`. For 2-slot drivers the namespace string lands in the
   schema slot. For no-schema drivers (MySQL) it lands in the db slot.

   `output-namespace` blank → `:schema` is `nil`: the workspace database isn't
   provisioned yet and QP/transform consumers treat it as having no output
   mapping."
  [db output-namespace]
  (let [components (set (driver/qualified-name-components (:engine db)))
        positions  (engine-namespace-positions db)
        schema     (when-not (str/blank? output-namespace) output-namespace)]
    (cond-> {}
      (:db components)     (assoc :db (:db positions))
      (:schema components) (assoc :schema schema)
      (and (:db components) (not (:schema components)))
      (assoc :db schema))))

(defn- database-workspace-schema
  "The trimmed, non-blank `database-workspace-schema` database-local setting of `database`,
   or nil. A value that is not a string counts as none."
  [database]
  ;; `PUT /api/database/:id` stores the value untrimmed. An edit of the app DB can store a value that is not a
  ;; string.
  (let [schema (get-in database [:settings :database-workspace-schema])]
    (when (string? schema)
      (not-empty (str/trim schema)))))

(defn- workspace-schema-row
  "The update row of `database` that sets its `database-workspace-schema` to `schema`, or drops it for nil."
  [{:keys [id settings]} schema]
  {:id       id
   :settings (if schema
               (assoc settings :database-workspace-schema schema)
               (dissoc settings :database-workspace-schema))})

(defn- worktree-database
  "The connection details and output schema that the remote sync worktree this thread works in has for the Database
   with `db-id`, as `{:database_id :details :output_schema}`, or nil: always in the default worktree."
  [db-id]
  (get (workspace-instance-database/worktree-workspace-databases) db-id))

(defn- instance-workspace-of-default-worktree
  "The workspace of the default worktree, the instance's: see [[current-workspace]]."
  []
  (when (ws.settings/workspaces-enabled)
    {:databases (into {}
                      (keep (fn [database]
                              (when-let [schema (database-workspace-schema database)]
                                [(:id database) schema])))
                      (ws.db/all-databases))}))

(defn current-workspace
  "The workspace this instance is, as `{:databases {<db-id> <schema>}}`, or nil when
   the `workspaces-enabled` setting is off. In a remote sync worktree other than the
   default one, the workspace of that worktree, or nil when it has none."
  []
  (if (app-db/non-default-worktree?)
    (when-let [rows (not-empty (workspace-instance-database/worktree-workspace-databases))]
      {:databases (update-vals rows :output_schema)})
    (instance-workspace-of-default-worktree)))

(defenterprise check-database-workspace-schema-write!
  "EE impl: throw a 400 when a write would change a database's `database-workspace-schema` from `stored-schema` to
   `new-schema` while the `MB_WORKSPACES_ENABLED` env var is set, to either value. Does nothing when the two are
   equal, so a write of the stored value passes. Under the env var the schema changes only through `config.yml` or
   a restart with new configuration, which do not call this.

   Ungated like [[workspace-mode?]]: the lock holds whatever the token state."
  :feature :none
  [stored-schema new-schema]
  (when (and (not= stored-schema new-schema)
             (some? (some-> (setting/env-var-value :workspaces-enabled) setting/string->boolean)))
    (throw (ex-info (tru "database-workspace-schema can''t be changed at runtime while the MB_WORKSPACES_ENABLED env var is set. Change it in config.yml, or restart with new configuration.")
                    {:status-code 400}))))

(defn check-instance-workspace-schemas-unlocked!
  "Throw the 400 of [[check-database-workspace-schema-write!]] when [[set-instance-workspace!]] with `schemas`
   would change or clear any database's `database-workspace-schema`."
  [schemas]
  (doseq [database (ws.db/all-databases)]
    (check-database-workspace-schema-write! (database-workspace-schema database)
                                            (some-> (get schemas (:id database)) str/trim)))
  nil)

(defn- do-with-output-schemas-lock
  "Call `thunk` in an app-DB transaction and return its value, while no other thread or node is in this function. Each
  write of the output schema of a workspace runs in it, and so does what a run in a remote sync worktree records of its
  copy (see [[do-in-unchanged-worktree-workspace]])."
  [thunk]
  (cluster-lock/with-cluster-lock ::output-schemas
    ;; on H2 the lock opens no transaction
    (t2/with-transaction [_conn]
      (thunk))))

(defn- check-output-schemas-free
  "Throw a 400 when another workspace already writes to one of `outputs`, a sequence of `[database-id schema]` pairs:
  that of a remote sync worktree other than the one this thread works in, or, unless that is the default worktree, the
  instance's. Two workspaces with one schema would replace each other's copies and read each other's rows."
  [outputs]
  (when-let [database-ids (not-empty (into [] (comp (map first) (distinct)) outputs))]
    (let [taken (into (or (ws.db/output-schemas-of-other-worktrees database-ids) #{})
                      (keep (fn [[id database]]
                              (when-let [schema (database-workspace-schema database)]
                                [id schema])))
                      (when (app-db/non-default-worktree?)
                        (ws.db/database-id->database database-ids)))]
      (when-let [[database-id schema] (some taken outputs)]
        (throw (ex-info (tru "Another workspace already writes to schema {0} of database {1}." schema database-id)
                        {:status-code 400 :database_id database-id :schema schema}))))))

(mu/defn set-instance-workspace! :- :nil
  "Make this instance a workspace: set each database's `database-workspace-schema` from
   `schemas`, a map of database id to schema, then turn `workspaces-enabled` on. Clears
   the schema of every database not in `schemas`. A database whose schema changes, or is
   cleared because it is not in `schemas`, loses its remap rows. The writes run in one
   transaction, and the flag is written last. If the flag write throws, no schema is
   stored. Other nodes see the flag only after the commit, so they see every schema no
   later than the flag. On this node, other threads see the flag before the commit.
   When the transaction rolls back, reloads this process's settings cache, so that
   [[workspace-mode?]] matches the stored flag.
   Throws a 400 for an unknown database id, for a schema that a remote sync worktree's
   workspace writes to, when this instance manages workspaces, or while
   `MB_WORKSPACES_ENABLED=false`.
   Trims each schema, so a repeat call with `\" ws \"` matches the stored `\"ws\"`
   and keeps the remap rows."
  [schemas :- [:map-of ::lib.schema.id/database ms/NonBlankString]]
  (try
    (do-with-output-schemas-lock
     (fn []
       (let [schemas   (update-vals schemas str/trim)
             databases (ws.db/all-databases)]
         (when-let [unknown (seq (remove (set (map :id databases)) (keys schemas)))]
           (throw (ex-info (str "Unknown database ids: " (pr-str (vec unknown)))
                           {:status-code 400 :database_ids (vec unknown)})))
         (app-db/with-default-worktree-scope
           (check-output-schemas-free (seq schemas)))
         (let [changed (filterv #(not= (get schemas (:id %)) (database-workspace-schema %)) databases)]
           (database/update-databases! (mapv #(workspace-schema-row % (get schemas (:id %))) changed) {:databases changed})
           ;; Rows pointing at the old schema would keep redirecting reads there.
           (when (seq changed)
             (app-db/with-default-worktree-scope
               (table-remapping/delete-table-remappings-of-databases! (mapv :id changed)))))
         (ws.settings/workspaces-enabled! true))))
    (catch Throwable e
      ;; The setter puts the flag in this process's settings cache before the commit, and a rollback does not
      ;; undo that. Reload the cache from the app DB.
      (setting/restore-cache!)
      (throw e)))
  nil)

(mr/def ::worktree-workspace-database
  "One Database of the workspace of a remote sync worktree: its id, the output schema, and the whole connection
  details that the worktree uses in place of the Database's own."
  [:map
   [:database_id ::lib.schema.id/database]
   [:schema      ms/NonBlankString]
   [:details     ::warehouses.schema/database.connection-details]])

(defn- check-worktree-details-connect!
  "Throw a 400 with the driver's reason when `details` do not connect to the warehouse of `database`."
  [{:keys [id engine]} details]
  ;; the engine is the Database's own, so an H2 or SQLite one may be tested, as when its own details are edited
  (when-let [{:keys [message]} (binding [driver.settings/*allow-testing-h2-connections*     true
                                         driver.settings/*allow-testing-sqlite-connections* true]
                                 (warehouses/test-database-connection engine details))]
    (throw (ex-info (str message) {:status-code 400 :database_id id}))))

(defn- close-worktree-pools!
  "Close the connection pools to the Databases with `database-ids` that this node opened with the details of the remote
   sync worktree this thread works in, after a write to those details."
  [database-ids]
  (sql-jdbc/invalidate-worktree-pools! (app-db/worktree-id) database-ids))

(mu/defn set-worktree-workspace! :- :nil
  "Make the remote sync worktree this thread works in, which must not be the default one, a workspace of its own for
   each of `databases`, and for no other Database: it connects to one with those details in place of the Database's
   own, and its transforms on it write to that output schema. Trims each schema.

   Throws a 400, and changes nothing, in the default worktree, for an unknown database id, for a database named twice,
   for a router or destination database of database routing, for a schema that another worktree or the instance's own
   workspace writes to for the database, for details that do not connect, and when this instance manages workspaces.

   For each database whose schema changes or that leaves the workspace, deletes the worktree's remappings and copy
   records, and the checkpoints of its incremental transforms: they are of copies in a schema that the worktree no
   longer writes to. Closes the worktree's connection pools of each database whose details change or that leaves."
  [databases :- [:sequential ::worktree-workspace-database]]
  (when-not (app-db/non-default-worktree?)
    (throw (ex-info (tru "Only a remote sync worktree other than the default one has connection details of its own.")
                    {:status-code 400})))
  (when (ws.db/any-workspace-exists?)
    (throw (ex-info (tru "This instance manages workspaces, so it can''t run in workspace mode.")
                    {:status-code 400})))
  (let [known (ws.db/database-id->database (mapv :database_id databases))]
    (when-let [unknown (seq (remove known (map :database_id databases)))]
      (throw (ex-info (str "Unknown database ids: " (pr-str (vec unknown)))
                      {:status-code 400 :database_ids (vec unknown)})))
    (when-let [repeated (seq (keep (fn [[id n]] (when (> n 1) id)) (frequencies (map :database_id databases))))]
      (throw (ex-info (str "Database ids named more than once: " (pr-str (vec repeated)))
                      {:status-code 400 :database_ids (vec repeated)})))
    ;; a routed connection goes to the current user's destination, with that Database's own login
    (doseq [{:keys [database_id]} databases
            :when (workspace-database/database-routed? (known database_id))]
      (throw (ex-info (tru
                       "Database {0} is a router or a destination of database routing, so it can''t have a workspace."
                       database_id)
                      {:status-code 400 :database_id database_id})))
    (doseq [{:keys [database_id details]} databases]
      (check-worktree-details-connect! (known database_id) details)))
  (let [rows           (mapv (fn [{:keys [database_id schema details]}]
                               {:database_id database_id :output_schema (str/trim schema) :details details})
                             databases)
        id->row        (u/index-by :database_id rows)
        changed-in-row (fn [stored column]
                         (into []
                               (comp (remove #(= (column %) (column (id->row (:database_id %)))))
                                     (map :database_id))
                               stored))]
    (close-worktree-pools!
     (do-with-output-schemas-lock
      (fn []
        (check-output-schemas-free (map (juxt :database_id :output_schema) rows))
        (let [stored   (ws.db/worktree-workspace-databases)
              ;; the remappings of a database name copies in its old schema, which the worktree no longer writes to
              replaced (changed-in-row stored :output_schema)]
          (when (seq replaced)
            (table-remapping/delete-table-remappings-of-databases! replaced)
            (table-workspace-copy/delete-copies-of-databases! replaced)
            (transforms/forget-checkpoints! replaced))
          (workspace-instance-database/replace-worktree-workspace-databases! rows)
          (changed-in-row stored :details)))))))

(defn delete-stale-table-remappings!
  "Delete, in one statement, the default worktree's remap rows of each Database of `changes`, `{:previous-object
  :object}` maps of its row before and after a write, whose `database-workspace-schema` the write changed from one it
  had. Those rows point at the old schema and would keep redirecting reads there. A database that had no schema has no rows of its own, and
  keeps the ones an upgrade carried over."
  [changes]
  (when-let [database-ids (not-empty (into []
                                           (comp (filter (fn [{:keys [previous-object object]}]
                                                           (and (some? (database-workspace-schema previous-object))
                                                                (not= (database-workspace-schema previous-object)
                                                                      (database-workspace-schema object)))))
                                                 (map (comp :id :object)))
                                           changes))]
    (app-db/with-default-worktree-scope
      (table-remapping/delete-table-remappings-of-databases! database-ids)))
  nil)

(defn- clear-instance-workspace-of-default-worktree!
  "[[clear-current-workspace!]] in the default worktree."
  []
  (ws.settings/workspaces-enabled! false)
  ;; The setting's setter deletes the remap rows only when the value changes. Delete
  ;; them here too, so that rows left while the setting was already off also go.
  (app-db/with-default-worktree-scope
    (table-remapping/delete-all-table-remappings!))
  nil)

(defn clear-current-workspace!
  "Turn `workspaces-enabled` off and delete every `:model/TableRemapping` row of the default worktree.
   Leaves each database's `database-workspace-schema` in place; it has no effect
   while the instance is not a workspace. Throws a 400 when `MB_WORKSPACES_ENABLED=true`,
   since that value wins over the stored one.

   In a remote sync worktree other than the default one, deletes that worktree's workspace,
   its remappings, its copy records and the checkpoints of its incremental transforms instead,
   and leaves the instance's alone."
  []
  (if (app-db/non-default-worktree?)
    (do (do-with-output-schemas-lock
         (fn []
           (table-remapping/delete-all-table-remappings!)
           (table-workspace-copy/delete-all-copies!)
           (transforms/forget-checkpoints! nil)
           (workspace-instance-database/delete-worktree-workspace-databases!)))
        (sql-jdbc/invalidate-worktree-pools! (app-db/worktree-id)))
    (clear-instance-workspace-of-default-worktree!)))

(defn translate-instance-workspace-setting!
  "Startup step for the removed `instance-workspace` setting, stored or set by
   `MB_INSTANCE_WORKSPACE`. When it names a workspace and `workspaces-enabled` is neither
   stored nor set by its env var, store each of its databases' schemas as
   `database-workspace-schema`, skipping database ids that no longer exist, then turn
   `workspaces-enabled` on. The remap rows stay: they point at the schemas the old setting
   named, which are the ones stored. Then delete the stored value, so that only the new
   settings say whether this instance is a workspace. Without this step an upgraded sidecar
   leaves workspace mode, and its transforms write the production tables."
  []
  (when-let [{:keys [databases]} (ws.settings/instance-workspace)]
    (when-not (or (setting/db-stored-value :workspaces-enabled)
                  (setting/env-var-value :workspaces-enabled))
      (log/warn (str "Translating the removed instance-workspace setting into workspaces-enabled and"
                     " database-workspace-schema"))
      (t2/with-transaction [_conn]
        (let [pairs (vec (for [[database-id {:keys [output]}] databases
                               :let  [database (ws.db/database (parse-long (name database-id)))
                                      schema   (some-> (or (:schema output) (:db output)) str/trim not-empty)]
                               :when (and database schema)]
                           [database schema]))]
          (database/update-databases! (mapv (fn [[database schema]] (workspace-schema-row database schema)) pairs)
                                      {:databases (mapv first pairs)}))
        (ws.settings/workspaces-enabled! true)))
    (when (setting/db-stored-value :instance-workspace)
      (ws.settings/instance-workspace! nil)))
  nil)

(defenterprise workspace-mode?
  "EE impl: true iff this instance is a workspace (the `workspaces-enabled` setting is on), or the remote sync
   worktree this thread works in has a workspace of its own for any Database. Single source of truth for gating
   features that conflict with workspace remapping (DB routing, impersonation, writeback, CSV upload, model
   persistence). Use [[db-workspace-namespace]] when you need per-database scoping.

   Deliberately ungated on premium features: a workspace instance may boot from
   `config.yml` or env vars *before* its token is installed; if it is a workspace,
   we refuse incompatible features regardless of token state."
  :feature :none
  []
  (or (ws.settings/workspaces-enabled)
      (boolean (seq (workspace-instance-database/worktree-workspace-databases)))))

(defenterprise workspace-database-exists?
  "EE impl: whether any WorkspaceDatabase row, or the workspace of any remote sync worktree, references the Database
   with `database-id`. Ungated like [[workspace-mode?]]: rows outlive a lapsed token, and their teardown still
   connects to the database."
  :feature :none
  [database-id]
  (or (ws.db/database-has-workspace-databases? database-id)
      (ws.db/database-has-worktree-workspace-databases? database-id)))

(defn db-workspace-namespace-of-worktree
  "The output namespace map `{:db ?, :schema ?}` of the workspace that the remote sync
   worktree this thread works in has for `db-id`, or nil when it has none: always in
   the default worktree."
  [db-id]
  (when-let [{:keys [output_schema]} (worktree-database db-id)]
    (when-let [database (ws.db/database db-id)]
      (expand-output-namespace database output_schema))))

(defn do-in-unchanged-worktree-workspace
  "Call `thunk` in an app-DB transaction and return its value, if the remote sync worktree this thread works in still
   has a workspace for `db-id` whose output namespace is `written-namespace`, `{:db ?, :schema ?}`. Throws a 409
   otherwise. No write of that workspace commits while `thunk` runs."
  [db-id written-namespace thunk]
  (do-with-output-schemas-lock
   (fn []
     ;; the stored row, not [[worktree-database]]: a request can hold the workspace as it was when the request began
     (let [schema  (some #(when (= db-id (:database_id %)) (:output_schema %)) (ws.db/worktree-workspace-databases))
           current (when schema
                     (expand-output-namespace (ws.db/database db-id) schema))
           levels  (juxt (comp not-empty :db) (comp not-empty :schema))]
       (when-not (and current (= (levels current) (levels written-namespace)))
         (throw (ex-info (tru "The workspace of this worktree changed during the run, so the run is not recorded. Run the transform again.")
                         {:status-code 409 :database-id db-id})))
       (thunk)))))

(defenterprise workspace-worktree-id
  "EE impl: the id of the remote sync worktree whose workspace this thread uses for the Database with `db-id`: the
   worktree it works in when that worktree has a workspace of its own for the Database, else the default worktree.
   Ungated like [[workspace-mode?]]."
  :feature :none
  [db-id]
  (if (worktree-database db-id)
    (app-db/worktree-id)
    app-db/default-worktree-id))

(defenterprise worktrees-deleted!
  "EE impl: drop the workspaces that the enclosing `with-workspace-cache` read, and close the connection pools of the
   remote sync worktrees with `worktree-ids`. Ungated like [[workspace-mode?]]: the cleanup does not depend on the token."
  :feature :none
  [worktree-ids]
  (workspace-instance-database/drop-cache!)
  (run! sql-jdbc/invalidate-worktree-pools! worktree-ids))

(defenterprise worktree-workspace-details
  "EE impl: the connection details that the remote sync worktree this thread works in uses in place of those of the
   Database with `db-id`, or nil when it has no workspace of its own for it. Ungated like [[workspace-mode?]]: a
   worktree's transforms must never write with the Database's own login."
  :feature :none
  [db-id]
  (:details (worktree-database db-id)))

(defn- db-workspace-namespace-of-default-worktree
  "[[db-workspace-namespace]] of the instance's workspace."
  [db-id]
  (when (ws.settings/workspaces-enabled)
    (when-let [database (ws.db/database db-id)]
      (some->> (database-workspace-schema database)
               (expand-output-namespace database)))))

(defn db-workspace-namespace
  "Return the workspace output namespace map `{:db ?, :schema ?}` for `db-id`, or
   `nil` when this instance is not a workspace or the database has no
   `database-workspace-schema`. Either key may be absent depending on the driver's
   `qualified-name-components`. In a remote sync worktree with a workspace of its own
   for `db-id`, the namespace of that workspace."
  [db-id]
  (or (db-workspace-namespace-of-worktree db-id)
      (db-workspace-namespace-of-default-worktree db-id)))

(defn list-remappings
  "Return the TableRemapping rows of the remote sync worktree this thread works in, ordered by id."
  []
  (ws.db/table-remappings))

;;; ------------------------------------- Manager-side helpers ------------------------------------------------

(defn- assert-workspace-exists [workspace-id]
  (when-not (ws.db/workspace-exists? workspace-id)
    (throw (ex-info "Workspace not found"
                    {:status-code 404 :workspace_id workspace-id}))))

(def ^:private in-flight-stale-after
  "How long after the last write to any of a workspace's database rows a row of
  that workspace that marks running work still counts as in flight. After that,
  such a row is treated as left behind by a crashed instance, so a delete tears
  it down instead of refusing. A create or deprovision that spends longer than
  this on one database also looks crashed. The two busy checks share this
  window and count different statuses: see [[assert-workspace-not-busy]] and
  [[unfinished-databases-recently?]]. Each status write sets the row's
  `updated_at` from this instance's clock when the write runs, and the cutoff
  uses the same clock."
  (t/minutes 15))

(defn- workspace-busy-exception
  "The 409 with error code `workspace_busy` for the workspace `workspace-id`."
  [workspace-id]
  (ex-info "Workspace is busy: a create or deprovision is still running on one of its databases. Nothing was changed. Retry once it finishes."
           {:status-code  409
            :error-code   "workspace_busy"
            :workspace_id workspace-id}))

(defn- assert-workspace-not-busy
  "Refuse (409, error code `workspace_busy`) while a create or deprovision is still
  running on any of the workspace's databases. Without this, a delete waits on
  the row lock that the running provisioning holds, then fails, or wins the lock
  and makes the create fail. It counts a `:provisioning` or `:deprovisioning` row
  while any row of the workspace was last updated within
  [[in-flight-stale-after]]. It does not count an
  `:unprovisioned` row: a failed create can leave one, and its 500 asks for a
  delete."
  [workspace-id]
  (when (ws.db/workspace-has-in-flight-databases? workspace-id
                                                  (t/minus (t/offset-date-time) in-flight-stale-after))
    (throw (workspace-busy-exception workspace-id))))

(defn- unfinished-databases-recently?
  "Whether a database of the workspace `workspace-id` is `:unprovisioned`, `:provisioning` or `:deprovisioning` while
  any database of the workspace was last updated within [[in-flight-stale-after]]. One query checks all three
  statuses: with one query per status, a row that changes status between the queries could be seen by neither."
  [workspace-id]
  (ws.db/workspace-has-unfinished-databases-since? workspace-id (t/minus (t/offset-date-time) in-flight-stale-after)))

(defn- assert-database-exists [database-id]
  (or (ws.db/database database-id)
      (throw (ex-info "Database not found"
                      {:status-code 404 :database_id database-id}))))

(defn- assert-database-eligible-for-workspaces [database]
  (when-not (workspace-database/database-eligible-for-workspaces? database)
    (throw (ex-info "Workspaces are not enabled for this database"
                    {:status-code 400 :database_id (:id database)}))))

(defn- assert-input-schemas
  "Return `input-schemas`, refusing (400, with `message`) an empty list for a driver that has schemas.
   On such a driver an empty list leaves the workspace nothing to read. On the
   `schema-filters` drivers (Postgres, Redshift, SQL Server) it is also unsafe: the
   workspace config's inclusion filter is then blank, and a blank filter syncs every
   schema, the workspace's own output schema included. Empty is legitimate only for
   schemaless drivers (MySQL), where the connection's bound database scopes sync instead.
   The `:schemas` check matches the drivers [[metabase-enterprise.workspaces.config]]
   builds a schema filter for; keep the two in step."
  [database input-schemas message]
  (when (and (empty? input-schemas)
             (driver.u/supports? (:engine database) :schemas database))
    (throw (ex-info message {:status-code 400 :database_id (:id database)})))
  input-schemas)

(defn- new-workspace-database
  "The WorkspaceDatabase to insert for `database`: `:provisioning`, with all of the database's known schemas as its
  input schemas. Refuses (400) a database that is not eligible for workspaces, see
  [[workspace-database/database-eligible-for-workspaces?]], and one with no input schemas on a driver with schemas,
  see [[assert-input-schemas]]."
  [database]
  (assert-database-eligible-for-workspaces database)
  {:database_id   (:id database)
   :input_schemas (assert-input-schemas database
                                        (workspace-database/database-input-schemas database)
                                        "Database has no synced schemas to use as workspace inputs; sync it first")
   :status        :provisioning})

;;; ------------------------------------- Manager-side reads --------------------------------------------------

(defn get-workspace
  "Return the Workspace with the given `id`, hydrated with `:databases` and `:creator`.
   Returns nil if not found."
  [id]
  (workspace/get-workspace id))

(defn list-workspaces
  "Return all Workspaces, each hydrated with `:databases` and `:creator`."
  []
  (workspace/list-workspaces))

;;; ------------------------------------- Manager-side writes -------------------------------------------------

(defn- combined-exception
  "One exception carrying every failure in `throwables`: the first is the cause,
  the rest are attached as suppressed (the JDK mechanism for multiple failures
  on one throwable). The message is the messages the databases returned, joined
  into one line. The ex-data is shaped so the API error middleware returns just
  that message — without it, an uncaught 500 dumps the full `Throwable->map`
  cause chain into the response. `data` is merged in, and must carry the
  `:status-code`."
  ^Throwable [throwables data]
  (let [message       (str/join "; " (map #(or (ex-message %) (str (class %))) throwables))
        ^Throwable ex (ex-info message
                               (merge {:message message
                                       :errors  {:_error message}}
                                      data)
                               (first throwables))]
    (run! #(.addSuppressed ex ^Throwable %) (rest throwables))
    ex))

(defn- provision-workspace-databases!
  "Provision every `:provisioning` WorkspaceDatabase of the hydrated workspace `ws`
  synchronously (blocking), stopping at the first error. Returns nil when every
  database is provisioned, else `{:error t, :never-started ids}`: the error, and
  the ids of the rows after the failed one, whose provisioning never started."
  [ws]
  (loop [[wsd-id & more] (map :id (:databases ws))]
    (when wsd-id
      (if-let [t (try
                   (provisioning/provision-workspace-database! wsd-id provisioning/dispatching-provisioner)
                   nil
                   (catch Throwable t t))]
        {:error t, :never-started more}
        (recur more)))))

(defn- delete-never-started-workspace-database!
  "Delete the row `wsd-id`, whose provisioning never started, under its per-row lock. Init never ran for it, so the
  warehouse has nothing of its, and a teardown would drop a user and schema of its computed names that another
  parent may own."
  [wsd-id]
  (provisioning/with-workspace-database-lock wsd-id
    (workspace-database/delete-workspace-database! wsd-id)))

(defn- restore-workspace-database-status!
  "Set the WorkspaceDatabase `wsd` back to the status and `updated_at` it has in `wsd`, if it is `:deprovisioning`.
  `wsd` is the row as read before [[mark-workspace-databases-deprovisioning!]] marked it. The old `updated_at` matters
  for a row a crashed instance left `:provisioning` or `:deprovisioning`: with a new one, the busy check would refuse
  the next delete."
  [wsd]
  (workspace-database/transition-workspace-database-at! (:id wsd) :deprovisioning (:status wsd) (:updated_at wsd)))

(defn- teardown-or-restore!
  "Tear down the WorkspaceDatabase `wsd`, see [[provisioning/teardown-workspace-database!]], and return nil. When the
  teardown fails, set the row back to the status and `updated_at` it has in `wsd` if it is still `:deprovisioning`,
  see [[restore-workspace-database-status!]], and return the teardown's error, with any error of that write attached
  as suppressed."
  [wsd]
  (try
    (provisioning/teardown-workspace-database! wsd provisioning/dispatching-provisioner)
    nil
    (catch Throwable t
      (try
        (restore-workspace-database-status! wsd)
        (catch Throwable restore-t
          (.addSuppressed t restore-t)))
      t)))

(defn- teardown-or-mark-failed!
  "Tear down the WorkspaceDatabase `wsd`, see [[provisioning/teardown-workspace-database!]], and return nil. When the
  teardown fails, set the row `:teardown_failed` and return the teardown's error, with any error of that write
  attached as suppressed. A failed destroy already sets the row `:teardown_failed`. A failure before the destroy
  leaves the row's status as it was, which does not show that its teardown failed."
  [wsd]
  (try
    (provisioning/teardown-workspace-database! wsd provisioning/dispatching-provisioner)
    nil
    (catch Throwable t
      (try
        (provisioning/mark-workspace-database-teardown-failed! (:id wsd))
        (catch Throwable mark-t
          (.addSuppressed t mark-t)))
      t)))

(def ^:private workspace-databases-lock-timeout-seconds
  "Max wait for another request to finish deciding a change to the same workspace's databases."
  60)

(defn- do-with-workspace-databases-lock
  "Run `thunk` while holding the cluster lock of the list of databases of the Workspace `workspace-id`. An add, a
  remove and a delete each hold it from their read of the workspace's database rows to the write that marks their
  change in those rows, so that of two of them on one workspace the second reads the first one's mark. None holds
  it during warehouse work. A create does not take it: nothing can name a workspace before its create has
  committed every row.

  The lock row is held on its own connection and the lock opens no transaction around `thunk`, on every app DB as on
  H2: a throw reaches the caller as thrown. In a lock's transaction, a delete's refusal would roll back its marks
  instead of setting them back, and Toucan2 rebuilds an `ExceptionInfo` that leaves a transaction without its
  suppressed exceptions, which lose the set-back failures. Call it outside a transaction: inside one, the writes of
  `thunk` commit with the caller, after the lock is released."
  [workspace-id thunk]
  (cluster-lock/with-detached-cluster-lock {:lock            (keyword "metabase-enterprise.workspaces.core"
                                                                      (str "workspace-databases-" workspace-id))
                                            :timeout-seconds workspace-databases-lock-timeout-seconds}
    (thunk)))

(defn- mark-workspace-databases-deprovisioning!
  "Set every WorkspaceDatabase of `workspace-id` to `:deprovisioning`, so the busy checks refuse other requests while
  a delete tears the workspace down. Refuses (409, error code `workspace_busy`) while a create or deprovision is
  running. Returns the rows as they were before the mark; each keeps the status and `updated_at` to set back when
  its teardown fails before the warehouse call. A `:never_started` row is not marked: its teardown only deletes it.

  Two concurrent deletes cannot both mark a row. This one reads the rows before the busy check, and each mark is
  conditional on the status it read. So another delete's mark either shows in the busy check, or makes a mark here
  update no row. Then this delete sets back the rows it marked and refuses. An error from setting a row back is
  attached to the 409 as suppressed, and that row stays `:deprovisioning`. A workspace whose rows are all older
  than [[in-flight-stale-after]] is not covered: two deletes can both take over a stale `:deprovisioning` row."
  [workspace-id]
  (let [wsds (ws.db/workspace-databases workspace-id)
        now  (t/offset-date-time)]
    (assert-workspace-not-busy workspace-id)
    (u/reduce! (fn [marked wsd]
                 (when-not (pos? (workspace-database/transition-workspace-database-at!
                                  (:id wsd) (:status wsd) :deprovisioning now))
                   ;; each marked row gets its attempt, and the caller still gets the 409
                   (let [failures        (into [] (keep #(try
                                                           (restore-workspace-database-status! %)
                                                           nil
                                                           (catch Throwable t t)))
                                               marked)
                         ^Throwable busy (if (empty? failures)
                                           (workspace-busy-exception workspace-id)
                                           (ex-info (str "Workspace is busy: another request is changing it, and some of its"
                                                         " databases could not be set back. Retry in 15 minutes.")
                                                    (ex-data (workspace-busy-exception workspace-id))))]
                     (run! #(.addSuppressed busy %) failures)
                     (throw busy)))
                 (conj marked wsd))
               []
               (remove #(= :never_started (:status %)) wsds))
    wsds))

(defn- teardown-workspace-databases!
  "Tear down every WorkspaceDatabase of `workspace-id` — any state, blocking.
  Marks them `:deprovisioning` first, see [[mark-workspace-databases-deprovisioning!]].
  Mirrors [[provision-workspace-databases!]], but continues past failures so each
  row gets its attempt: rows whose teardown succeeds are deleted immediately
  (progress is persisted per row, so an instance crash midway loses nothing);
  rows whose teardown fails are kept. A failed destroy leaves its row
  `:teardown_failed`. A row whose teardown failed and that is still
  `:deprovisioning` is set back to the status it had: the failure came before the
  warehouse call (a lock timeout, a failed lookup), or after a destroy that
  succeeded. An error from setting the status back is attached to that row's
  failure as suppressed, and the row stays `:deprovisioning`, so the busy check
  refuses a delete until every row of the workspace is older than
  [[in-flight-stale-after]]. Throws the combined failures when any teardown
  failed: with the failure's own `:status-code` when there is one failure, else 500."
  [workspace-id]
  (let [failures (into []
                       (keep teardown-or-restore!)
                       (do-with-workspace-databases-lock
                        workspace-id
                        #(mark-workspace-databases-deprovisioning! workspace-id)))]
    (when (seq failures)
      ;; a single failure keeps its status, such as a driver's 409 naming what must happen before a retry
      (throw (combined-exception failures
                                 {:status-code (or (when (= 1 (count failures))
                                                     (:status-code (ex-data (first failures))))
                                                   500)})))))

(defn- clean-up-failed-create!
  "Clean up every WorkspaceDatabase of `workspace-id` after its create failed. Deletes the rows with ids in
  `never-started`, see [[delete-never-started-workspace-database!]], and tears down every other row. Continues past
  failures, so each row gets its attempt. Sets a never-started row that it cannot delete to `:never_started`, so a
  later delete skips the warehouse teardown of that row. Sets any other row whose cleanup fails to
  `:teardown_failed`: a failed destroy already does, and a failure before the destroy leaves the row's status as it
  was. A row left `:provisioning` would refuse a delete as busy, and a row left `:provisioned` would make the failed
  create look like one that succeeded. Throws the combined failures (500) when any cleanup failed. An error from
  setting the status is attached to that row's failure as suppressed."
  [workspace-id never-started]
  (let [never-started? (set never-started)
        failures       (into []
                             (keep (fn [wsd]
                                     (if (never-started? (:id wsd))
                                       (try
                                         (delete-never-started-workspace-database! (:id wsd))
                                         nil
                                         (catch Throwable t
                                           (try
                                             (provisioning/mark-workspace-database-never-started! (:id wsd))
                                             (catch Throwable mark-t
                                               (.addSuppressed t mark-t)))
                                           t))
                                       (teardown-or-mark-failed! wsd))))
                             (ws.db/workspace-databases workspace-id))]
    (when (seq failures)
      (throw (combined-exception failures {:status-code 500})))))

(defn- create-running-exception
  "The 409 with error code `workspace_busy` for a same-key retry while a create or a delete of the workspace with that
  key is still running. `ws-id` is that workspace, or nil when a failed create has already deleted it."
  [ws-id]
  (ex-info "A create or delete of the workspace with this idempotency key is still running. Retry once it finishes."
           (cond-> {:status-code 409
                    :error-code  "workspace_busy"}
             ws-id (assoc :workspace_id ws-id))))

(defn- idempotency-key-violation?
  "Whether `t` is a duplicate-key error on the unique index `idx_workspace_idempotency_key_creator_id`. H2, PostgreSQL,
  MySQL and MariaDB all name the violated index in the error message; H2 writes it in upper case."
  [^Throwable t]
  (and (= :duplicate-key (sql-errors/error-kind t))
       (boolean (some #(some-> (ex-message %)
                               u/lower-case-en
                               (str/includes? "idx_workspace_idempotency_key_creator_id"))
                      (take-while some? (iterate ex-cause t))))))

(defn- insert-workspace-or-find-retried!
  "Insert the Workspace and its WorkspaceDatabase rows. Returns `{:created ws}`, or
  `{:retried ws-id}` when the creator already has a Workspace with `idempotency_key`.
  The unique index on (idempotency_key, creator_id) decides which of two concurrent
  requests inserts; the other inserts nothing. When the workspace with this key was
  deleted, by a failed create, between the insert and the lookup, refuses (409,
  error code `workspace_busy`) as for a create that is still running: the database's
  error names the index, the key and the creator. Rethrows a duplicate-key error
  that comes from another constraint."
  [{:keys [creator_id idempotency_key] :as params}]
  (try
    {:created (workspace/create-workspace! params)}
    (catch Throwable t
      (if-let [ws-id (and idempotency_key
                          (= :duplicate-key (sql-errors/error-kind t))
                          (ws.db/workspace-id-by-idempotency-key creator_id idempotency_key))]
        {:retried ws-id}
        (throw (if (and idempotency_key (idempotency-key-violation? t))
                 (create-running-exception nil)
                 t))))))

(defn- assert-create-not-running
  "Refuse (409, error code `workspace_busy`) while [[unfinished-databases-recently?]] holds for the workspace `ws-id`.
  A create inserts all its rows `:provisioning`, then provisions them one at a time. A row whose provisioning fails
  turns `:unprovisioned` before the create's cleanup tears it down, so an `:unprovisioned` row counts too. A running
  delete sets its rows `:deprovisioning`, so a retry during a delete is refused too."
  [ws-id]
  (when (unfinished-databases-recently? ws-id)
    (throw (create-running-exception ws-id))))

(defn- retried-workspace
  "Returns the hydrated workspace `ws-id`, which an earlier create with the same
  idempotency key made. Refuses (409, `workspace_busy`) while that create, or a
  delete of the workspace, is still running, see [[assert-create-not-running]]. When the workspace has no databases,
  or a database that is not `:provisioned`, the retry answers 500 with `workspace_id`
  and `cleanup_required`: the create failed and kept the workspace, the create
  stopped (a crash) and no database of the workspace was updated within
  [[in-flight-stale-after]], or a later delete failed. The key stays taken until
  the workspace is deleted."
  [ws-id]
  (assert-create-not-running ws-id)
  (let [ws (workspace/get-workspace ws-id)]
    (when (or (empty? (:databases ws))
              (not-every? #(= :provisioned (:status %)) (:databases ws)))
      (let [message "The workspace created with this idempotency key is not fully provisioned: its create failed or stopped, or a later delete failed. Delete the workspace (`workspace_id`), then create again with a new key."]
        (throw (ex-info message
                        {:status-code      500
                         :message          message
                         :errors           {:_error message}
                         :workspace_id     ws-id
                         :cleanup_required true
                         :response/keys    #{:workspace_id :cleanup_required}}))))
    ws))

(defn create-workspace!
  "Create a new Workspace, attach the databases with ids `database_ids` — each must
   exist (404) and be eligible for workspaces (400, see
   [[workspace-database/database-eligible-for-workspaces?]]) — with all of their
   known schemas as `input_schemas` (400 when a driver with schemas has none, see
   [[assert-input-schemas]]), and provision each database (blocking).
   Returns the created workspace, hydrated.

   The workspace and its WorkspaceDatabase rows are committed BEFORE provisioning
   starts — deliberately NOT one big transaction. Every row is inserted
   `:provisioning`, so a delete gets the 409 `workspace_busy` until the create
   ends, also before a row's turn comes. The rows are the durable record of
   warehouse resources that may (partially) exist, so they must survive an
   instance crash mid-provision; a rollback would erase them while the warehouse
   objects live on. Cleanup after a provisioning failure is therefore explicit:
   the rows whose provisioning never started are deleted, and every other
   database is torn down. When the cleanup removes everything, the Workspace
   row is deleted and the provisioning error is rethrown with its own
   `:status-code` (500 when it has none). When the cleanup itself fails, the
   workspace is kept with the failed rows, so the leak stays visible and the
   teardown can be retried via delete, and the error is a 500, as it is when the
   cleanup succeeds but deleting the Workspace row fails. A kept row is
   `:teardown_failed`, or `:never_started` when its provisioning never started.
   When the status write fails, or the read of the rows, a row keeps the status
   it had.
   Either way the error's `:cleanup_required` says whether the workspace was kept
   and still needs that delete.

   An optional `idempotency_key` makes the create safe to retry. It is stored on the
   Workspace row, unique per creator. When the creator already has a workspace with
   that key, nothing is provisioned: the call returns that workspace, refuses with
   409 (`workspace_busy`) while a create or delete of that workspace is still running, or
   answers 500 with `workspace_id` and `cleanup_required` when that workspace has
   no databases or one that is not `:provisioned`. The rest of a retry's params
   are not compared with the original's. A failed create whose cleanup deleted its
   workspace frees the key."
  [{:keys [name creator_id database_ids idempotency_key]}]
  (let [;; `:provisioning` from the insert, so the busy check refuses a delete before a database's turn comes
        databases (mapv #(new-workspace-database (assert-database-exists %)) database_ids)
        {ws :created retried-id :retried}
        (insert-workspace-or-find-retried! {:name            name
                                            :creator_id      creator_id
                                            :idempotency_key idempotency_key
                                            :databases       databases})]
    (if retried-id
      (retried-workspace retried-id)
      (do
        (when-let [{t :error, never-started :never-started} (provision-workspace-databases! ws)]
          (let [cleanup-error (try
                                (clean-up-failed-create! (:id ws) never-started)
                                nil
                                ;; Cleanup failed: the workspace and the failed rows are
                                ;; kept so the teardown can be retried via delete. The
                                ;; errors are not logged (raw warehouse errors are
                                ;; sensitive), but the caller gets them in the
                                ;; response, as it does from a failed delete.
                                (catch Throwable cleanup-t cleanup-t))
                delete-error  (when-not cleanup-error
                                (try
                                  (workspace/delete-workspace! (:id ws))
                                  nil
                                  ;; a fixed message: a raw app-DB error can name tables
                                  (catch Throwable delete-t
                                    (ex-info "Could not delete the workspace row." {} delete-t))))
                ;; either way the Workspace row survives, and only a delete removes it
                kept-error    (or cleanup-error delete-error)]
            ;; a single failure keeps its status, like a driver's 409 for a role it refuses
            ;; a kept workspace's id goes to the client, which must delete it
            (throw (combined-exception (cond-> [t] kept-error (conj kept-error))
                                       (cond-> {:status-code      (if kept-error
                                                                    500
                                                                    (or (:status-code (ex-data t)) 500))
                                                :cleanup_required (some? kept-error)
                                                :response/keys    #{:cleanup_required}}
                                         kept-error (-> (assoc :workspace_id (:id ws))
                                                        (update :response/keys conj :workspace_id)))))))
        (workspace/get-workspace (:id ws))))))

;;; ------------------------------------- Add and remove one database ----------------------------------------

(defn- assert-no-database-unfinished
  "Refuse (409, error code `workspace_busy`) while [[unfinished-databases-recently?]] holds for `workspace-id`. An add
  and a remove count `:unprovisioned` too, as [[assert-create-not-running]] does: a create whose provisioning just
  failed is about to tear down every row of its workspace and delete it."
  [workspace-id]
  (when (unfinished-databases-recently? workspace-id)
    (throw (workspace-busy-exception workspace-id))))

(defn- attached-workspace-database
  "The WorkspaceDatabase in `wsds` of the Database `database-id`, or nil."
  [wsds database-id]
  (some #(when (= database-id (:database_id %)) %) wsds))

(defn- assert-attached-database-provisioned
  "Refuse (409, error code `workspace_database_not_provisioned`) an add of the database that `wsd` already attaches
  to the workspace unless `wsd` is `:provisioned`: an earlier add, create or remove of it failed or stopped."
  [wsd]
  (when-not (= :provisioned (:status wsd))
    (throw (ex-info (str "This database is already attached to the workspace and is not provisioned: an earlier add, "
                         "create or removal failed or stopped. Remove the database from the workspace, then add it "
                         "again.")
                    {:status-code  409
                     :error-code   "workspace_database_not_provisioned"
                     :workspace_id (:workspace_id wsd)
                     :database_id  (:database_id wsd)}))))

(defn- assert-workspace-has-databases
  "Refuse (409, error code `workspace_has_no_databases`) an add to a workspace whose databases `wsds` are none. Only a
  create that is failing, or a create or delete that failed or stopped, leaves such a workspace, and a failing
  create is about to delete it."
  [workspace-id wsds]
  (when (empty? wsds)
    (throw (ex-info (str "This workspace has no databases: its create or a delete of it failed or is still running. "
                         "Delete the workspace and create a new one.")
                    {:status-code  409
                     :error-code   "workspace_has_no_databases"
                     :workspace_id workspace-id}))))

(defn- attach-database!
  "Decide an add of `database` to `workspace-id`. Call it under [[do-with-workspace-databases-lock]]. Returns the
  new `:provisioning` WorkspaceDatabase, which the busy checks count until the add ends, or nil when the workspace
  already has the database `:provisioned`. Throws the refusals of [[add-workspace-database!]]. The insert is its
  only write and comes after every check, so a refusal leaves nothing to undo."
  [workspace-id database]
  (let [wsds (ws.db/workspace-databases workspace-id)]
    (assert-no-database-unfinished workspace-id)
    (if-let [attached (attached-workspace-database wsds (:id database))]
      (assert-attached-database-provisioned attached)
      (do
        (assert-workspace-has-databases workspace-id wsds)
        (workspace/create-workspace-database! workspace-id (new-workspace-database database))
        (attached-workspace-database (ws.db/workspace-databases workspace-id) (:id database))))))

(defn- provision-added-workspace-database!
  "Provision the `:provisioning` WorkspaceDatabase `wsd` (blocking). When the provisioning fails, tears the row down,
  which deletes it, see [[teardown-or-mark-failed!]], and throws: the provisioning error with its own `:status-code`
  (500 when it has none) when the teardown removed the row, else a 500 that combines both errors. The error's
  `:cleanup_required` says whether the row was kept. A row that the failed provisioning already deleted is left
  alone."
  [wsd]
  (when-let [t (try
                 (provisioning/provision-workspace-database! (:id wsd) provisioning/dispatching-provisioner)
                 nil
                 (catch Throwable t t))]
    (let [cleanup-error (teardown-or-mark-failed! wsd)]
      (throw (combined-exception (cond-> [t] cleanup-error (conj cleanup-error))
                                 {:status-code      (if cleanup-error
                                                      500
                                                      (or (:status-code (ex-data t)) 500))
                                  :cleanup_required (some? cleanup-error)
                                  :response/keys    #{:cleanup_required}})))))

(defn add-workspace-database!
  "Attach the Database `database-id` to the existing Workspace `workspace-id` and provision it (blocking). Returns
  the workspace, hydrated. The warehouse objects and the rows of the workspace's other databases are not changed.

  Throws a 404 when the workspace or the database does not exist. Refuses with a 409 (`workspace_busy`), changing
  nothing, while a create, add, remove or delete is running on any of the workspace's databases, see
  [[assert-no-database-unfinished]].

  A retry is safe. When the workspace already has the database and it is `:provisioned`, nothing is provisioned and
  the call returns the workspace, also when the database is no longer eligible for workspaces. When it has the
  database in another status, refuses with a 409 (`workspace_database_not_provisioned`):
  [[remove-workspace-database!]] it, then add it again.

  A database the workspace does not have must be eligible for workspaces and have input schemas (400, see
  [[new-workspace-database]]), as for [[create-workspace!]]. Refuses with a 409 (`workspace_has_no_databases`) to
  add to a workspace with no databases, see [[assert-workspace-has-databases]].

  The row is committed `:provisioning` before the warehouse work starts, for the reasons [[create-workspace!]]
  gives. When the provisioning fails, the new row is torn down and deleted, the workspace is as it was before the
  call, and the provisioning error is rethrown with its own `:status-code` (500 when it has none). When that
  cleanup fails too, the row is kept `:teardown_failed` and the error is a 500: [[remove-workspace-database!]]
  retries the teardown. The error's `:cleanup_required` says whether the row was kept."
  [workspace-id database-id]
  (assert-workspace-exists workspace-id)
  (let [database (assert-database-exists database-id)]
    (some-> (do-with-workspace-databases-lock workspace-id #(attach-database! workspace-id database))
            provision-added-workspace-database!)
    (workspace/get-workspace workspace-id)))

(defn- detach-database!
  "Decide a remove of the Database `database-id` from `workspace-id`. Call it under
  [[do-with-workspace-databases-lock]]. Returns the WorkspaceDatabase to tear down, as it was before this call set it
  `:deprovisioning`: it keeps the status and `updated_at` that [[restore-workspace-database-status!]] sets back.
  Returns nil for a `:never_started` row, which it deletes: the warehouse has nothing of it. Throws the refusals of
  [[remove-workspace-database!]]. The mark or the delete is its only write and comes after every check, so a
  refusal leaves nothing to undo."
  [workspace-id database-id]
  (let [wsds (ws.db/workspace-databases workspace-id)
        wsd  (or (attached-workspace-database wsds database-id)
                 (throw (ex-info "This database is not attached to the workspace."
                                 {:status-code 404 :workspace_id workspace-id :database_id database-id})))]
    (when (= 1 (count wsds))
      (throw (ex-info (str "Cannot remove the only database of a workspace: a workspace with no databases has no "
                           "config. Delete the workspace instead.")
                      {:status-code  409
                       :error-code   "workspace_last_database"
                       :workspace_id workspace-id
                       :database_id  database-id})))
    (assert-no-database-unfinished workspace-id)
    (if (= :never_started (:status wsd))
      (do (delete-never-started-workspace-database! (:id wsd))
          nil)
      (do (when-not (pos? (workspace-database/transition-workspace-database-at!
                           (:id wsd) (:status wsd) :deprovisioning (t/offset-date-time)))
            (throw (workspace-busy-exception workspace-id)))
          wsd))))

(defn remove-workspace-database!
  "Tear down the warehouse isolation of the Database `database-id` in the Workspace `workspace-id` (blocking), then
  delete its WorkspaceDatabase row and the `TableRemapping` rows into its output namespace. The warehouse objects
  and the rows of the workspace's other databases are not changed. Works on a row in any status, as
  [[delete-workspace!]] does: it retries the teardown of a `:teardown_failed` or `:unprovisioned` row, and deletes a
  `:never_started` row with no warehouse call. Returns nil.

  Throws a 404 when the workspace does not exist or does not have the database. Refuses with a 409
  (`workspace_last_database`) to remove the only database of a workspace, which would leave it with no config:
  [[delete-workspace!]] removes such a workspace. Refuses with a 409 (`workspace_busy`), changing nothing, while a
  create, add, remove or delete is running on any of the workspace's databases, see
  [[assert-no-database-unfinished]].

  When the teardown fails, the row is kept and the failure is rethrown with its own `:status-code` (500 when it has
  none), so the remove can be retried. Only a failure of the warehouse teardown itself leaves the row
  `:teardown_failed`. A failure before the warehouse call leaves the row's status as it was."
  [workspace-id database-id]
  (assert-workspace-exists workspace-id)
  (when-let [t (some-> (do-with-workspace-databases-lock workspace-id #(detach-database! workspace-id database-id))
                       teardown-or-restore!)]
    (throw (combined-exception [t] {:status-code (or (:status-code (ex-data t)) 500)})))
  nil)

(defn- plan-schema-change
  "What changing the input schemas `current` of a database by `adds` and `removes` takes, as `{:grant :revoke
  :input_schemas}`, each sorted. `synced` is the set of schemas an add may name, and `output-schema` is the
  workspace's own. Every schema in `adds` is granted and every one in `removes` revoked, listed or not, so a repeated
  request repairs access that an earlier, failed request left different from the list. Refuses (400):

  - a schema in both `adds` and `removes`;
  - an add of a name that a warehouse may resolve to a workspace output schema
    ([[workspace-database/workspace-output-schema-name?]]), whatever `synced` holds;
  - an add of a schema not in `synced`;
  - a remove of a name that a warehouse may resolve to `output-schema`
    ([[workspace-database/schema-name-collation-key]]): its revoke would take away the workspace user's own schema;
  - a remove of a schema in neither `current` nor `synced`, so a misspelled name fails rather than revoke nothing,
    and only stored or synced names reach the warehouse. A remove that `current` no longer names passes while its
    schema has synced tables. A grant that failed part-way may have granted schemas that `current` does not name;
    each is synced, as every add is, so a remove of it passes. On a driver without schemas (MySQL), where both sets
    are empty, every remove is refused."
  [current output-schema synced adds removes]
  (let [current (set current)
        adds    (set adds)
        removes (set removes)]
    (when-let [both (seq (set/intersection adds removes))]
      (throw (ex-info (str "Schemas both added and removed: " (str/join ", " (sort both)))
                      {:status-code 400})))
    ;; `synced` leaves these out, but a request may name one in a spelling that the warehouse resolves to it
    (when-let [outputs (seq (filter workspace-database/workspace-output-schema-name? adds))]
      (throw (ex-info (str "Workspace output schemas cannot be added: " (str/join ", " (sort outputs)))
                      {:status-code 400})))
    (when-let [unknown (seq (remove synced adds))]
      (throw (ex-info (str "No synced tables in schema(s) " (str/join ", " (sort unknown)) ". Check the name. A schema "
                           "needs at least one table, synced in Metabase: if its tables were created since the last "
                           "sync, sync the database, then retry.")
                      {:status-code 400})))
    (let [output-key (workspace-database/schema-name-collation-key output-schema)]
      (when (some #(= output-key (workspace-database/schema-name-collation-key %)) removes)
        (throw (ex-info (str "Cannot remove the workspace's output schema " output-schema)
                        {:status-code 400}))))
    (when-let [unknown (seq (remove (set/union current synced) removes))]
      (throw (ex-info (str "Schemas the workspace does not read and the database has no synced tables in: "
                           (str/join ", " (sort unknown)) ". A remove that a request already applied is no longer in "
                           "input_schemas: leave it out of a repeat.")
                      {:status-code 400})))
    {:grant         (vec (sort adds))
     :revoke        (vec (sort removes))
     :input_schemas (vec (sort (set/difference (set/union current adds) removes)))}))

(defn- assert-database-allows-schema-change
  "Refuse (400) a schema change on `database` that would reach the wrong warehouse or add access where workspaces are
  off. A router or destination database refuses every change: its connection would send the statements to another
  database. Otherwise a change with `adds` needs a database eligible for workspaces, and a change with only removes
  needs nothing more: with the `database-enable-workspaces` setting off, a workspace can still lose access."
  [database adds]
  (cond
    (workspace-database/database-routed? database)
    (throw (ex-info "This database is a router or a destination of database routing, so a workspace schema change would reach the wrong database"
                    {:status-code 400 :database_id (:id database)}))

    (seq adds)
    (assert-database-eligible-for-workspaces database)))

(defn- check-provisioned-workspace-database
  "Return the WorkspaceDatabase `wsd` of the database `database-id` of the workspace `workspace-id`. Refuses with 404
  for a nil `wsd`; with 409 `workspace_busy` while a create, a delete, or an add or remove of a database is running on
  the workspace, by the rule delete uses ([[assert-workspace-not-busy]]); and with 409
  `workspace_database_not_provisioned` when `wsd` is not `:provisioned`, such as a `:provisioning` row that a crashed
  create left once the workspace's rows are older than [[in-flight-stale-after]]."
  [workspace-id database-id wsd]
  (when-not wsd
    (throw (ex-info "Database not found in this workspace"
                    {:status-code 404, :workspace_id workspace-id, :database_id database-id})))
  (assert-workspace-not-busy workspace-id)
  (when-not (= :provisioned (:status wsd))
    (throw (ex-info (format (str "The workspace's database %d is %s, not provisioned, and nothing is running on it. Remove "
                                 "the database from the workspace and add it again, or delete the workspace.")
                            database-id (name (:status wsd)))
                    {:status-code  409
                     :error-code   "workspace_database_not_provisioned"
                     :workspace_id workspace-id
                     :database_id  database-id})))
  wsd)

(defn- schema-change-running-exception
  "The 409 `workspace_busy` for a schema change of the database `database-id` of workspace `workspace-id` that finds
  another change of that database holding its lock."
  [workspace-id database-id]
  (ex-info "Another change to this workspace database is running. Nothing was changed. Retry once it finishes."
           {:status-code  409
            :error-code   "workspace_busy"
            :workspace_id workspace-id
            :database_id  database-id}))

(defn- get-workspace-or-404
  "[[get-workspace]], refusing with 404 when the workspace no longer exists."
  [workspace-id]
  (or (get-workspace workspace-id)
      (throw (ex-info "Workspace not found" {:status-code 404 :workspace_id workspace-id}))))

(defn- provisioned-workspace-database
  "The WorkspaceDatabase of the database `database-id` of workspace `workspace-id`, refused (404, 409) as
  [[check-provisioned-workspace-database]] refuses it."
  [workspace-id database-id]
  (->> (ws.db/workspace-databases workspace-id)
       (some #(when (= database-id (:database_id %)) %))
       (check-provisioned-workspace-database workspace-id database-id)))

(defn- checked-schema-change
  "The [[plan-schema-change]] of a change by `adds` and `removes` of the WorkspaceDatabase `wsd`, after the checks
  that need no warehouse: 400 from [[assert-database-allows-schema-change]] and from the plan, and 400 for a change
  that leaves no schema on a driver with schemas. `wsd` must be one [[check-provisioned-workspace-database]] passed."
  [wsd adds removes]
  (let [database (ws.db/database (:database_id wsd))
        _        (assert-database-allows-schema-change database adds)
        synced   (set (workspace-database/database-input-schemas database))
        plan     (plan-schema-change (:input_schemas wsd) (:output_namespace wsd) synced adds removes)]
    (assert-input-schemas database (:input_schemas plan) "A workspace database must keep at least one input schema")
    plan))

(defn change-workspace-schemas!
  "Add the schemas `add` to the input schemas of the database `database_id` of workspace `workspace-id`, and remove
  the schemas `remove` (blocking): revoke the workspace user's read access on each schema removed, grant it on each
  schema added, then record the new list. Returns the workspace, hydrated. The endpoint
  `POST /api/ee/workspace-manager/:id/schemas` states what a caller sees, and how to repeat a request that failed.
  [[dry-run-change-workspace-schemas]] makes the same checks and changes nothing.

  Refuses with:
  - 404 when the workspace does not exist or does not have the database, also when a delete removed it during the
    change;
  - 400 for a router or destination database; for an add when the database is no longer eligible for workspaces; for
    a schema in both lists; for an add that a warehouse may resolve to a workspace output schema, or that has no
    synced tables; for a remove that the list does not name and that has no synced tables, or that a warehouse may
    resolve to the workspace's output schema; and for a change that leaves no schema on a driver with schemas;
  - 409 `workspace_busy` while a create, a delete, or an add or remove of a database is running on the workspace, or
    another change of this database holds its lock; 409 `workspace_database_not_provisioned` when the database is in
    any other status but `:provisioned`.

  The revoke runs first and the grant after it; [[provisioning/change-input-schemas!]] states what a failure of each
  leaves."
  [workspace-id {database-id :database_id, adds :add, removes :remove}]
  (assert-workspace-exists workspace-id)
  ;; checked before the lock too, so a request that a create or delete refuses does not touch the lock
  (let [wsd (provisioned-workspace-database workspace-id database-id)]
    (assert-database-allows-schema-change (ws.db/database database-id) adds)
    (provisioning/do-with-workspace-database-lock-or-busy
     (:id wsd)
     (schema-change-running-exception workspace-id database-id)
     (fn []
       ;; and under the lock, with what a create, a delete, a settings change or a sync did while this request waited
       (let [wsd (check-provisioned-workspace-database workspace-id database-id (ws.db/workspace-database (:id wsd)))
             {:keys [grant revoke input_schemas]} (checked-schema-change wsd adds removes)]
         (provisioning/change-input-schemas! wsd provisioning/dispatching-provisioner revoke grant input_schemas))))
    (get-workspace-or-404 workspace-id)))

(defn dry-run-change-workspace-schemas
  "What [[change-workspace-schemas!]] with the same arguments would return, changing nothing: it makes the checks of
  [[change-workspace-schemas!]] that need no warehouse, refusing as it does, and returns the workspace with the
  database's `input_schemas` replaced by the planned list. It takes no lock and makes no warehouse call, so the
  refusals of the warehouse call, and the 409 for another change holding the lock, come only from
  [[change-workspace-schemas!]]: a dry run that returns does not promise that the change succeeds."
  [workspace-id {database-id :database_id, adds :add, removes :remove}]
  (assert-workspace-exists workspace-id)
  (let [wsd                     (provisioned-workspace-database workspace-id database-id)
        {:keys [input_schemas]} (checked-schema-change wsd adds removes)]
    (update (get-workspace-or-404 workspace-id) :databases
            (fn [databases]
              (mapv #(cond-> % (= database-id (:database_id %)) (assoc :input_schemas input_schemas)) databases)))))

(defn abandon-teardown-failed-databases!
  "Delete every `:teardown_failed` WorkspaceDatabase of workspace `id` without a
  warehouse teardown, logging the identifiers of what may remain. Use it when the
  warehouse is gone for good and the teardown can never succeed. Refuses with a
  409 (`workspace_busy`), deleting nothing, while a create or deprovision is
  running on any of the workspace's databases. Returns nil."
  [id]
  (assert-workspace-exists id)
  (assert-workspace-not-busy id)
  (run! provisioning/abandon-teardown-failed-workspace-database! (ws.db/workspace-databases id)))

(defn delete-workspace!
  "Tear down every database's warehouse isolation (blocking), then
  delete the workspace. There is no partial deletion: each WorkspaceDatabase is
  either fully torn down (warehouse footprint confirmed gone, row deleted) or
  kept. Every database gets its teardown attempt even when earlier ones fail; if
  any of them fail, the workspace is kept alongside the failed rows and one
  exception combining all the failures is thrown, so the delete can be retried.
  Progress is persisted per row, so an instance crash midway loses nothing.
  App-DB `TableRemapping` rows are always cleared, so query routing is never
  left dangling. Refuses with a 409 (`workspace_busy`) while a create or
  deprovision is still running on any of its databases; a `:provisioning` or
  `:deprovisioning` row left behind by a crashed instance is torn down once
  every row of the workspace is older than [[in-flight-stale-after]]. Before its first warehouse call, the
  delete sets every database `:deprovisioning`, so a second delete gets that 409
  while this one runs. Returns nil."
  [id]
  (assert-workspace-exists id)
  (teardown-workspace-databases! id)
  (workspace/delete-workspace! id)
  nil)
