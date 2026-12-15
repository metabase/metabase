(ns ^:mb/driver-tests metabase-enterprise.workspaces.e2e-test
  "End-to-end workspace test against the real warehouse for each
   workspace-supported driver.

   Stands up the full pipeline the way `config.yml` does in production:
   provisions an isolation schema + workspace user via
   `workspaces.provisioning/*`, builds the canonical `config.yml` map via
   `workspaces.config/build-workspace-config`, round-trips it through YAML,
   and passes it to `advanced-config.file/initialize!` — which runs the same
   `:databases` and `:workspace` section loaders the
   child instance uses at boot. Then it runs a transform whose target gets
   rewritten to the isolation schema, and verifies that visibility from
   Metabase's perspective is confined to the input schema — neither the
   app-db `Table` rows nor `describe-database` should ever surface the
   isolation schema.

   Driver branches: JDBC drivers (Postgres/MySQL/SQL Server/Redshift/
   ClickHouse) seed tables via `jdbc/execute!` and probe via `jdbc/query` against
   an `admin-spec` JDBC db-spec. BigQuery uses the BigQuery Java API via
   `metabase.driver.bigquery-cloud-sdk.workspace-test-util`, loaded at call time
   through `requiring-resolve` -- that test ns lives under
   `modules/drivers/bigquery-cloud-sdk/test/` and isn't on every test-runner
   classpath, so a static `:require` would fail at compile time on non-BQ runs.
   The deftest body stays driver-agnostic via the `case admin-driver` dispatch
   inside each helper below."
  (:require
   [clj-http.client :as http]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [environ.core :as env]
   [metabase-enterprise.advanced-config.file :as advanced-config.file]
   [metabase-enterprise.workspaces.config :as ws.config]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.driver :as driver]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.query-processor :as qp]
   [metabase.server.instance :as server.instance]
   [metabase.settings.core :as setting]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.yaml :as yaml]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :web-server))

(defn- random-suffix
  "Eight hex chars from a random UUID — uniquifies the per-run schema/table/user
   identifiers so we don't collide with leftover state in the shared test DB."
  []
  (subs (str (random-uuid)) 0 8))

(def workspaces-supported-drivers
  "Drivers covered by the full e2e. Mirror the set of drivers that declare
   `:workspace true` in their `database-supports?` map -- update both when
   adding a workspace-supported driver.

   JDBC drivers go through `jdbc/execute!`+`jdbc/query`; `:bigquery-cloud-sdk`
   goes through the BQ Java API via
   `metabase.driver.bigquery-cloud-sdk.workspace-test-util` (loaded lazily
   via `requiring-resolve`). Each helper below dispatches on driver.

   The `workspace-full-e2e-test` exercises this whole set. The smaller
   `native-transform-references-prior-canonical-output-test` deliberately
   runs on `#{:postgres :mysql}` only -- not because Redshift/etc.
   aren't workspace-supported, but because that test depends on
   workspace-user `describe-database` returning the source table, and
   on Redshift the workspace user's `describe-database` returns
   `{:tables #{}}` even when USAGE/SELECT grants are intact (root cause
   pending investigation; see that test's docstring). Don't add drivers
   to the smaller test without first fixing the underlying sync visibility."
  #{:postgres :sqlserver :clickhouse :mysql :redshift
    ;; currently this is very flaky in CI causing the entire bigquery driver
    ;; to be quarantined. for now we disable just this one test so we can
    ;; bring back the rest of it, but this still needs investigation.
    #_:bigquery-cloud-sdk})

(defn- three-slot-driver?
  "True when the driver emits `db.schema.table` (SQL Server / BigQuery).
   Drives whether the workspace input/output namespace map populates `:db`."
  [driver]
  (boolean (some #{:db} (driver/qualified-name-components driver))))

(defn- workspace-input-schema
  "Canonical input schema string for `add-database!`. For 2-slot drivers (and
   ClickHouse) it's the schema name. For MySQL — which has no schema layer —
   the same string is interpreted as the database name. For 3-slot drivers
   (SQL Server, BigQuery) the catalog is read from `Database.details`
   inside the driver's `grant!` impl; only the schema is supplied here."
  [_driver _admin-details main-schema]
  main-schema)

(defn- add-database!
  "Test helper: insert a WorkspaceDatabase row for `workspace-id` and provision it
   (blocking). Replaces the removed production add-database! for test setup."
  [workspace-id database-id input-schemas]
  (t2/with-transaction [_conn]
    (let [wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                          {:workspace_id     workspace-id
                                           :database_id      database-id
                                           :input_schemas    input-schemas
                                           :database_details {}
                                           :output_namespace ""})]
      ;; Postgres init refuses a cluster where PUBLIC can create objects in any database, the default in a cluster
      ;; created before Postgres 15 or upgraded from one. Redshift init refuses a cluster where PUBLIC can create
      ;; objects in any database or any schema of one, and `public` allows it by default in every database. The shared
      ;; test clusters are not this test's to change: metabase.driver.postgres.workspace-test and
      ;; metabase.driver.redshift-test cover those checks
      (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
        (if (= :redshift driver/*driver*)
          (with-redefs-fn {(requiring-resolve 'metabase.driver.redshift/check-no-public-create-in-cluster!) (constantly nil)}
            #(provisioning/provision-single! wsd-id))
          (provisioning/provision-single! wsd-id))))))

;;; -------------------- driver-branched helpers --------------------
;;;
;;; `admin-warehouse` is polymorphic: a JDBC db-spec map for JDBC drivers, a
;;; `BigQuery` Java client for `:bigquery-cloud-sdk`. Helpers dispatch on
;;; `driver` and pick the right access path. The deftest body stays
;;; driver-agnostic.

(defn- admin-warehouse
  "Build whatever `admin-warehouse` value the rest of the helpers need for
   this driver."
  [driver admin-details]
  (case driver
    :bigquery-cloud-sdk ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/admin-client) admin-details)
    (sql-jdbc.conn/connection-details->spec driver admin-details)))

(defn- qualified-table-sql
  "Return the dialect-correct schema-qualified table reference for a native SQL
   string, e.g. `\"PUBLIC\".\"VENUES\"` on Postgres, `` `project.dataset.table` ``
   on BigQuery."
  [driver admin-details schema table]
  (case driver
    :bigquery-cloud-sdk (format "`%s.%s.%s`"
                                ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/project-id) admin-details) schema table)
    (sql.u/quote-name driver :table schema table)))

(defn- create-table-tail
  "Driver-specific suffix appended to `CREATE TABLE ...` statements. ClickHouse
   requires every MergeTree-family table to declare a storage engine and (for
   MergeTree-family) an ORDER BY key; SQL drivers don't. Mirror
   `driver-isolation-test/create-table-tail`."
  [driver]
  (case driver
    :clickhouse " ENGINE = MergeTree() ORDER BY id"
    ""))

(defn- create-source-table!
  "Driver-aware CREATE TABLE + INSERT for the e2e source table."
  [driver admin-warehouse admin-details schema table]
  (let [qual (qualified-table-sql driver admin-details schema table)]
    (case driver
      :bigquery-cloud-sdk
      (do
        ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/execute!) admin-warehouse (format "CREATE TABLE %s (id INT64, v STRING)" qual))
        ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/execute!) admin-warehouse (format "INSERT INTO %s (id, v) VALUES (1, 'a'), (2, 'b'), (3, 'c')" qual)))

      (let [int-type  (sql.tx/field-base-type->sql-type driver :type/Integer)
            text-type (sql.tx/field-base-type->sql-type driver :type/Text)
            tail      (create-table-tail driver)]
        (jdbc/execute! admin-warehouse [(format "CREATE TABLE %s (id %s, v %s)%s" qual int-type text-type tail)])
        (jdbc/execute! admin-warehouse [(format "INSERT INTO %s (id, v) VALUES (1, 'a'), (2, 'b'), (3, 'c')" qual)])))))

(defn- create-output-table!
  "Pre-create the canonical *output* target with `rows` (each `[id v]`). Used
   by the canonical-table-protection test to seed `main_schema.tgt-name` with
   distinct rows before the workspace transform writes to that same name."
  [driver admin-warehouse admin-details schema table rows]
  (let [values (str/join ", " (map (fn [[id v]] (format "(%d, '%s')" id v)) rows))
        qual   (qualified-table-sql driver admin-details schema table)]
    (case driver
      :bigquery-cloud-sdk
      (do
        ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/execute!) admin-warehouse (format "CREATE TABLE %s (id INT64, v STRING)" qual))
        ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/execute!) admin-warehouse (format "INSERT INTO %s (id, v) VALUES %s" qual values)))

      (let [int-type  (sql.tx/field-base-type->sql-type driver :type/Integer)
            text-type (sql.tx/field-base-type->sql-type driver :type/Text)
            tail      (create-table-tail driver)]
        (jdbc/execute! admin-warehouse [(format "CREATE TABLE %s (id %s, v %s)%s" qual int-type text-type tail)])
        (jdbc/execute! admin-warehouse [(format "INSERT INTO %s (id, v) VALUES %s" qual values)])))))

(defn- canonical-schema-name
  "Pick the warehouse \"schema\" (in this test's vocabulary) the canonical input
   tables will live in for this driver.

   Schema-having JDBC drivers + BigQuery get a freshly-created per-run schema /
   dataset. MySQL has no schema-within-database — reuse the bound database;
   concurrency-isolation falls to the per-run table-name suffix."
  [driver run-id admin-details]
  (case driver
    :mysql (:db admin-details)
    (str "canonical_schema_" run-id)))

(defn- table-row-schema-value
  "Translate the warehouse \"schema\" name to the value Metabase stores in
   `:model/Table.schema` for this driver. MySQL reports no schema at all so
   synced Table rows have `:schema nil`. Other drivers store the schema name
   verbatim."
  [driver schema]
  (if (= :mysql driver) nil schema))

(defn- create-canonical-schema!
  "Create the canonical schema/dataset, except on MySQL (the bound database
   already exists)."
  [driver admin-warehouse admin-details schema]
  (case driver
    :mysql              nil
    :bigquery-cloud-sdk ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/create-dataset!)
                         admin-warehouse
                         ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/project-id) admin-details)
                         schema)
    ;; ClickHouse calls its top level a "database" — `CREATE SCHEMA` is a
    ;; syntax error there. Same drop counterpart in `drop-canonical-schema!`.
    :clickhouse (jdbc/execute!
                 admin-warehouse
                 [(format "CREATE DATABASE %s" (sql.u/quote-name driver :schema schema))])
    (jdbc/execute! admin-warehouse
                   [(format "CREATE SCHEMA %s" (sql.u/quote-name driver :schema schema))])))

(defn- drop-canonical-schema!
  "Driver-aware schema/dataset teardown for the e2e test's `finally` cleanup."
  [driver admin-warehouse admin-details schema src-name tgt-name]
  (case driver
    :mysql (doseq [t [src-name tgt-name]]
             (try (jdbc/execute! admin-warehouse
                                 [(format "DROP TABLE IF EXISTS %s"
                                          (qualified-table-sql driver admin-details schema t))])
                  (catch Throwable _ nil)))
    :clickhouse (jdbc/execute! admin-warehouse
                               [(format "DROP DATABASE IF EXISTS %s"
                                        (sql.u/quote-name driver :schema schema))])
    :bigquery-cloud-sdk (try ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/drop-dataset!) admin-warehouse
                                                                                                                        ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/project-id) admin-details)
                                                                                                                        schema)
                             (catch Throwable _ nil))
    (jdbc/execute! admin-warehouse
                   [(format "DROP SCHEMA IF EXISTS %s CASCADE"
                            (sql.u/quote-name driver :schema schema))])))

(defn- read-canonical-rows
  "Read all rows from `(schema.table)` on the warehouse via admin perms,
   returning a set of `[id v]` vectors. Used by the canonical-table-protection
   assertion."
  [driver admin-warehouse admin-details schema table]
  (case driver
    :bigquery-cloud-sdk
    (->> ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/query) admin-warehouse
                                                                                            (format "SELECT id, v FROM %s ORDER BY id"
                                                                                                    (qualified-table-sql driver admin-details schema table)))
         (map (fn [{:keys [id v]}] [(Long/parseLong id) v]))
         set)

    (->> (jdbc/query admin-warehouse
                     [(format "SELECT id, v FROM %s ORDER BY id"
                              (qualified-table-sql driver admin-details schema table))])
         (map (fn [row]
                (let [vs (vals row)]
                  (assert (= 2 (count vs))
                          "expected 2 columns from canonical select")
                  (vec vs))))
         set)))

(defn- set-workspace-mode!
  "Put this process in workspace mode, as `MB_WORKSPACES_ENABLED=true` does, or take it out, until the next call. The
  parent and the sidecar share this process: the parent part of a test runs outside workspace mode, and the sidecar
  part in it."
  [on?]
  (alter-var-root #'env/env (if on?
                              #(assoc % :mb-workspaces-enabled "true")
                              #(dissoc % :mb-workspaces-enabled)))
  (setting/restore-cache!))

(defn- load-sidecar-config!
  "Load `config` as the sidecar would at boot, which `MB_WORKSPACES_ENABLED=true` starts in workspace mode, and leave
   this process in workspace mode until [[leave-workspace-mode!]]. The parent and the sidecar share this JVM and app
   DB, so the parent's own workspace rows would trip the guard against parents; pretend they aren't there."
  [config]
  (set-workspace-mode! true)
  (mt/with-dynamic-fn-redefs [ws.db/any-workspace-exists? (constantly false)]
    (advanced-config.file/initialize! config)))

(defn- leave-workspace-mode!
  "Take this process out of the workspace mode that [[load-sidecar-config!]] put it in, and delete the remap rows of
  the worktree of this thread."
  []
  (set-workspace-mode! false)
  (table-remapping/delete-all-table-remappings!))

(defmacro ^:private with-committed-app-db-rows
  "Run `body` with the test helpers committing what they write to the app DB, where a top-level `mt/with-temp` would
  hold it in a rollback-only transaction. A workspace teardown deletes the workspace's TableRemapping rows on a
  connection of its own (see [[provisioning/teardown-workspace-database!]]). On MySQL and MariaDB that delete waits
  for a row that an open transaction inserted, and gives up only when the lock wait times out, after 50 seconds."
  [& body]
  `(mt/test-helpers-set-global-values!
     ~@body))

;; `^:synchronized` because workspace mode (the `MB_WORKSPACES_ENABLED` env var) is process-wide state, and the remap
;; rows are in the shared test app DB; running concurrently with other workspace-mode tests would cross-pollute.
;; one end-to-end lifecycle per driver: create, provision, transform, remap, read, destroy share state step to step
#_{:clj-kondo/ignore [:metabase/i-like-making-cams-eyes-bleed-with-horrifically-long-tests]}
(deftest ^:synchronized workspace-full-e2e-test
  (mt/test-drivers workspaces-supported-drivers
    (with-committed-app-db-rows
      (mt/with-premium-features #{:workspaces :config-text-file :transforms-basic :hosting}
        ;; The default test-time `db-connection-timeout-ms` is 5s. BigQuery's
        ;; first call through a freshly-built impersonated client (cold gRPC
        ;; handshake + impersonation token mint + `listDatasets`) regularly
        ;; needs >5s to return -- `init-from-config-file!`'s
        ;; `can-connect-with-details?` then trips its `do-with-timeout` and
        ;; throws `Timed out after 5.0 s` before the workspace-mode read path
        ;; can warm up. Bumping the timeout matches the production default and
        ;; gives the cold call room to complete.
        (mt/with-temporary-setting-values [db-connection-timeout-ms 30000]
          (ws.tu/with-redshift-describe-filter-disabled
            (fn []
              (testing "transform run on a workspaced DB → app db + describe-database stay in the input schema"
                (let [admin-driver driver/*driver*
                      admin-db (mt/db)
                      admin-details (:details admin-db)
                      admin-spec (admin-warehouse admin-driver admin-details)
                      run-id (random-suffix)
                      ;; All identifiers carry [[run-id]] — we share a single test DB across
                      ;; runs, so any leftover state from a failed run has to be
                      ;; distinguishable from this one.
                      main-schema (canonical-schema-name admin-driver run-id admin-details)
                      ;; Value Metabase stores in `:model/Table.schema` for synced tables.
                      ;; Equals [[main-schema]] for schema-having drivers; nil for MySQL.
                      tbl-schema  (table-row-schema-value admin-driver main-schema)
                      src-name (str "x_input_table_" run-id)
                      output-table-name (str "x_output_table_" run-id)]
                  (try
                    ;; --- Setup: DWH main schema + source table ---------------------------
                    ;; Schema-creation: most workspace-supported drivers accept `CREATE SCHEMA "<name>"`,
                    ;; but MySQL "schemas" are databases. See [[canonical-schema-name]] for why we
                    ;; reuse the bound database there instead of creating a fresh one.
                    (create-canonical-schema! admin-driver admin-spec admin-details main-schema)
                    (create-source-table! admin-driver admin-spec admin-details main-schema src-name)
                    ;; Diagnostic: confirm the source table exists in the warehouse before we
                    ;; lean on Metabase sync to surface it. If this fails, the problem is in
                    ;; the test-side DDL, not workspace code.
                    (let [warehouse-tables (case admin-driver
                                             :bigquery-cloud-sdk ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/list-tables) admin-spec
                                                                                                                                                          ((requiring-resolve 'metabase.driver.bigquery-cloud-sdk.workspace-test-util/project-id) admin-details)
                                                                                                                                                          main-schema)
                                             ;; No LIMIT/TOP — the source table is seeded with 3
                                             ;; rows above ([[create-source-table!]]); the assertion
                                             ;; below only needs >= 1 row, and avoiding `LIMIT`
                                             ;; keeps this portable across SQL Server (`TOP`) and
                                             ;; the LIMIT-aware drivers.
                                             (jdbc/query admin-spec
                                                         [(format "SELECT 1 FROM %s"
                                                                  (qualified-table-sql admin-driver admin-details main-schema src-name))]))]
                      (is (>= (count warehouse-tables) 1)
                          (str "warehouse source table " main-schema "." src-name " is not queryable")))
                    ;; TODO: copy this test, but instead of pre-seeding the canonical output table, leave it uncreated and
                    ;;       verify the workspace transform can create it from scratch. That would be a more direct test of the
                    ;;       transform's ability to write to the warehouse, without the wrinkle of pre-existing rows. The
                    ;;       canonical-table-protection test covers the "pre-existing rows stay intact" angle, so we have that
                    ;;       covered either way.
                    ;; --- Setup: pre-existing canonical OUTPUT table with distinct rows ---------
                    ;; The workspace transform writes to canonical {schema main-schema, name output-table-name}.
                    ;; We seed that table with rows BEFORE the workspace is provisioned so we can
                    ;; later verify (a) the workspace's view of the canonical name returns the
                    ;; transform's output (via remap), and (b) the canonical warehouse table itself
                    ;; was never mutated by the transform - the workspace transform only wrote to
                    ;; iso.<derived>, leaving the canonical contents intact.
                    (create-output-table! admin-driver admin-spec admin-details main-schema output-table-name
                                          [[99 "pre-existing"]
                                           [98 "still-pre-existing"]])
                    ;; --- Setup: a Metabase Database row attached to the warehouse with admin
                    ;; creds. The config-loader path (below) will rewrite its `:details` with
                    ;; workspace user creds + schema-filters when `initialize!` runs the
                    ;; `:databases` section, mirroring what a child instance does at boot.
                    (mt/with-temp [:model/Database ws-db {:engine  admin-driver
                                                          :details admin-details
                                                          :name    (str "ws-e2e-" run-id)}]
                      (let [{ws-id :id} (ws/create-workspace! {:name       (str "ws-e2e-" run-id)
                                                               :creator_id (mt/user->id :crowberto)})]
                        (try
                          ;; --- Stage 1: provision via the workspace provisioning entrypoint.
                          ;; Drives the same `init-workspace-isolation!` + `grant-workspace-read-access!`
                          ;; multimethods, but through `provisioning/provision-single!`, which writes
                          ;; the resulting `:database_details` and `:output_namespace` back to the
                          ;; `WorkspaceDatabase` row — the inputs `build-workspace-config` reads.
                          (add-database! ws-id (:id ws-db)
                                         [(workspace-input-schema admin-driver admin-details main-schema)])
                          ;; Sanity check: provisioning must have populated :output_namespace and flipped
                          ;; status to :provisioned. If empty, the workspace driver impl is broken.
                          (let [wsd (-> (ws/get-workspace ws-id) :databases first)]
                            (is (= :provisioned (:status wsd))
                                "WorkspaceDatabase provisioning did not reach :provisioned status")
                            (is (and (string? (:output_namespace wsd))
                                     (seq (:output_namespace wsd)))
                                (str "provisioning wrote an empty :output_namespace (got "
                                     (pr-str (:output_namespace wsd)) ")")))
                          ;; --- Stage 2: build the canonical config.yml-shaped map and round-trip
                          ;; through YAML, the same way a child instance receives the file from disk.
                          ;; The round-trip is load-bearing: [[build-workspace-config]] returns
                          ;; `:engine :postgres` (keyword), but the `:databases` section spec requires
                          ;; a string. [[yaml/parse-string]] or [[yaml/generate-string]] collapses keyword
                          ;; values to strings, matching the on-disk wire format.
                          (let [yaml-str (-> ws-id
                                             ws.config/build-workspace-config
                                             ws.config/config->yaml)
                                ;; Read the provisioned isolation schema name back from the WSD row;
                                ;; `provision-single!` derives it from the WSD id, not the workspace id.
                                wsd      (-> (ws/get-workspace ws-id) :databases first)
                                isolation-schema (:output_namespace wsd)]
                            ;;+---------------------------+
                            ;;|       Parent above        |
                            ;;+---------------------------+

                          ;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;;

                            ;;+---------------------------+
                            ;;|       Child  below        |
                            ;;+---------------------------+

                            ;; --- Stage 3: feed the parsed YAML to the file loader. This invokes
                            ;; `init-from-config-file!` for the `:databases` section (updates the
                            ;; existing Database row with merged workspace creds + schema-filters)
                            ;; and `apply-workspace-section!` for the `:workspace` section (resolves
                            ;; db names → ids and writes the `database-workspace-schema` settings).
                            (load-sidecar-config! (yaml/parse-string yaml-str))
                            ;; Diagnostic: the loader should have turned on workspace mode and rewritten the Database row's :details to workspace-user creds.
                            (is (ws/workspace-mode?)
                                "loading the sidecar's config did not put the instance into workspace mode")
                            ;; The Database row's `:details` was just rewritten by the loader. Re-read
                            ;; it so `mt/with-db` and the connection pool see the workspace-user creds.
                            (let [ws-db (t2/select-one :model/Database :id (:id ws-db))
                                  input-ns-db (when (three-slot-driver? admin-driver) (:db admin-details))]
                              (is (not= (:details admin-db) (:details ws-db))
                                  "loader did not rewrite Database :details with workspace-user creds")
                              ;; Regression guard: a colleague caught a pre-fix bug visually by spotting
                              ;; the iso DB name in the YAML's :db slot. Pin it down with an assertion so
                              ;; any future driver that puts :db into :database_details fails here loudly,
                              ;; not 100 lines downstream as "sync produced no rows".
                              (is (= (:db admin-details) (:db (:details ws-db)))
                                  (str "loader must preserve canonical :db on the workspace Database. "
                                       "If you see the isolation DB here, a driver's "
                                       "workspace-isolation-details is putting :db into :database_details, "
                                       "which the workspace config-loader merges over canonical :details "
                                       "and breaks the connection's bound database for sync."))
                              (mt/with-db ws-db
                                (sync/sync-database! (:id ws-db) {:scan :schema})
                                ;; Diagnostic: enumerate what sync produced so a missing src-table
                                ;; gives us a useful error instead of `(some? nil)`.
                                (let [synced (->> (t2/select :model/Table :db_id (:id ws-db) :active true)
                                                  (map #(select-keys % [:schema :name])))]
                                  (is (seq synced)
                                      "sync produced no Table rows at all — connection or schema-filter is wrong")
                                  (is (some #(= [tbl-schema src-name] [(:schema %) (:name %)]) synced)
                                      (str "sync did not surface " main-schema "." src-name
                                           " (Table.schema expected " (pr-str tbl-schema) ")"
                                           ". Synced tables: " (pr-str synced))))
                                ;; --- Action: define + run a transform ------------------
                                (let [src-table (t2/select-one :model/Table
                                                               :db_id (:id ws-db)
                                                               :schema tbl-schema
                                                               :name src-name)
                                      _ (is (some? src-table)
                                            "input-schema source table is synced before the transform runs")
                                      mp (mt/metadata-provider)
                                      query (lib/query mp (lib.metadata/table mp (:id src-table)))
                                      ;; the workspace transform-hook rewrites `:schema` to `isolation-schema`
                                      canonical-target-table {:type   :table
                                                              :schema main-schema
                                                              :name   output-table-name}]
                                  (mt/with-temp [:model/Transform transform
                                                 {:name   (str "transform-" run-id)
                                                  :source {:type :query :query query}
                                                  :target canonical-target-table}]
                                    (transforms.execute/execute! transform {:run-method :manual})
                                    ;; --- Assertion: app db tables stay in main schema ----
                                    (testing "app db Table entities are confined to the input schema"
                                      (let [tables (t2/select :model/Table :db_id (:id ws-db) :active true)
                                            iso-tbl-schema (table-row-schema-value admin-driver isolation-schema)]
                                        (is (some #(and (= tbl-schema (:schema %))
                                                        (= src-name (:name %)))
                                                  tables)
                                            "the input-schema source table appears in the app db")
                                        (is (some #(and (= tbl-schema (:schema %))
                                                        (= output-table-name (:name %)))
                                                  tables)
                                            "the input-schema output table appears in the app db")
                                        (if (= :mysql admin-driver)
                                          ;; MySQL stores `:schema nil` for every Table row regardless of
                                          ;; which database it lives in, so we can't distinguish input-DB
                                          ;; from isolation-DB rows via `:schema`. Instead probe the
                                          ;; warehouse directly: any tables actually in the isolation DB
                                          ;; should not show up as app-db Table rows under this Database.
                                          (let [iso-warehouse-tables
                                                (->> (jdbc/query admin-spec
                                                                 [(str/join ["SELECT table_name "
                                                                             "FROM information_schema.tables "
                                                                             "WHERE table_schema = ?"])
                                                                  isolation-schema])
                                                     (map :table_name)
                                                     set)
                                                leaked (filter #(contains? iso-warehouse-tables (:name %)) tables)]
                                            (is (= [] leaked)
                                                (str "no app-db Table row should point at a table living in the isolation DB " isolation-schema
                                                     " (leaked: " (pr-str (map :name leaked)) ")")))
                                          (is (= [] (filter #(= iso-tbl-schema (:schema %)) (map #(select-keys % [:schema :name]) tables)))
                                              "no app-db Table row points at the isolation schema"))))
                                    (testing "A table remapping record exists"
                                      ;; `:from_db` is the empty-string sentinel for 2-slot drivers (Postgres,
                                      ;; Redshift, ClickHouse) and the connection's bound DB for drivers whose
                                      ;; `qualified-name-components` populates `:db` (SQL Server, BigQuery,
                                      ;; MySQL).
                                      ;;
                                      ;; `:to_db` equals `:from_db` for drivers whose iso namespace lives in
                                      ;; the SAME DB as canonical (Postgres-family schema-based, SQL Server
                                      ;; schema-based). On MySQL the iso namespace is a different
                                      ;; DATABASE, so `:to_db` is the iso DB name (= isolation-schema).
                                      ;;
                                      ;; `:from_schema` is the canonical schema name on schema-having drivers,
                                      ;; and the empty-string sentinel on MySQL (no schema layer).
                                      (let [from-schema-stored (if (= :mysql admin-driver) "" main-schema)
                                            to-db-stored      (if (= :mysql admin-driver)
                                                                isolation-schema
                                                                (or input-ns-db ""))
                                            to-schema-stored  (if (= :mysql admin-driver) "" isolation-schema)]
                                        (is (= [{:to_schema       to-schema-stored
                                                 :from_schema     from-schema-stored
                                                 :from_table_name output-table-name
                                                 :from_db         (or input-ns-db "")
                                                 :to_db           to-db-stored
                                                 :database_id     (:id ws-db)}]
                                               (for [r (t2/select :model/TableRemapping :database_id (:id ws-db))]
                                                 (select-keys r [:to_schema :from_schema :from_table_name :from_db :to_db :database_id]))))))
                                    ;; --- Assertion: describe-database stays in main ------
                                    ;; describe-database reads JDBC's TABLE_SCHEM into `:schema`. For MySQL
                                    ;; that's always null, same as `:model/Table.schema`. Use `tbl-schema`
                                    ;; (the per-driver translation we already do for synced rows).
                                    (testing "describe-database returns only input-schema tables"
                                      (let [described (into [] (:tables (driver/describe-database admin-driver (driver.u/ensure-lib-database ws-db))))
                                            iso-tbl-schema (table-row-schema-value admin-driver isolation-schema)]
                                        (is (some #(and (= tbl-schema (:schema %))
                                                        (= src-name (:name %)))
                                                  described)
                                            "the input-schema source table is described")
                                        (if (= :mysql admin-driver)
                                          ;; On MySQL describe-database only enumerates the connection's
                                          ;; bound DB (`test-data`), so iso-DB tables can't appear here
                                          ;; at all. The assertion is trivially true; we still want SOMETHING
                                          ;; to confirm describe-database isn't returning iso-DB rows
                                          ;; (e.g., via a cross-DB enumeration bug).
                                          (let [iso-warehouse-tables (->> (jdbc/query admin-spec
                                                                                      ["SELECT table_name FROM information_schema.tables WHERE table_schema = ?"
                                                                                       isolation-schema])
                                                                          (map :table_name)
                                                                          set)]
                                            (is (not-any? #(contains? iso-warehouse-tables (:name %)) described)
                                                "no described table should physically live in the isolation DB"))
                                          (is (not-any? #(= iso-tbl-schema (:schema %)) described)
                                              "no isolation-schema table is described"))))
                                    ;; --- Assertion: a Card querying the canonical output table ----
                                    ;; reads the remapped (isolation-schema) data, not the canonical
                                    ;; main-schema table.
                                    (testing "card query returns the remapped isolation-schema table, not the canonical main-schema table"
                                      (let [out-table (t2/select-one :model/Table
                                                                     :db_id  (:id ws-db)
                                                                     :schema tbl-schema
                                                                     :name   output-table-name)
                                            {:keys [to_table_name]} (t2/select-one :model/TableRemapping
                                                                                   :database_id     (:id ws-db)
                                                                                   :from_table_name output-table-name)]
                                        (is (some? out-table)
                                            "canonical-named output table exists to represent the table that will exist as a result of the new transform running in production")
                                        ;; Diagnostic: the Card MBQL query downstream needs Fields on
                                        ;; out-table. If sync-table! after the transform run didn't
                                        ;; populate them, the QP throws "Table X has no Fields"
                                        ;; 100 lines into preprocess. Flag it here instead.
                                        (let [field-count (t2/count :model/Field :table_id (:id out-table) :active true)]
                                          (is (pos? field-count)
                                              (str "out-table Table id=" (:id out-table)
                                                   " (schema=" (pr-str (:schema out-table)) " name=" (pr-str (:name out-table)) ")"
                                                   " has no Field rows; transform-time sync did not populate columns")))
                                        (mt/with-temp [:model/Card card
                                                       {:name          (str "ws-e2e-card-" run-id)
                                                        :database_id   (:id ws-db)
                                                        :dataset_query {:database (:id ws-db)
                                                                        :type     :query
                                                                        :query    {:source-table (:id out-table)}}}]
                                          (let [rows (set (mt/rows (mt/process-query (:dataset_query card))))]
                                            (testing "card query returns the transform output"
                                              (is (= #{[1 "a"] [2 "b"] [3 "c"]} rows)
                                                  "card returns the rows the transform wrote to the isolation schema"))))
                                        (mt/with-temp [:model/Card card
                                                       {:name          (str "ws-e2e-card-native-" run-id)
                                                        :database_id   (:id ws-db)
                                                        :dataset_query {:database (:id ws-db)
                                                                        :type     :native
                                                                        :native   {:query (format "SELECT * FROM %s"
                                                                                                  (qualified-table-sql admin-driver
                                                                                                                       admin-details
                                                                                                                       isolation-schema
                                                                                                                       to_table_name))}}}]
                                          (let [rows (set (mt/rows (mt/process-query (:dataset_query card))))]
                                            (testing "querying the isolation table directly works like querying any other table"
                                              (is (= #{[1 "a"] [2 "b"] [3 "c"]} rows)))))
                                        ;; INTENTIONALLY DISABLED (GHY-3580): bare-table-name SQL.
                                        ;;
                                        ;; The two `mt/with-temp` blocks immediately above and below this one cover
                                        ;; the qualified-name flows:
                                        ;;   - above: `SELECT * FROM iso_schema.table` (workspace-side identifier)
                                        ;;   - below: `SELECT * FROM main_schema.table` (canonical identifier;
                                        ;;     Phase 2 rewrites it to iso)
                                        ;; The skipped variant covers `SELECT * FROM table` -- bare, unqualified.
                                        ;; That shape isn't supported yet because the Phase 2 SQLGlot rewriter keys
                                        ;; on `(schema, table)` pairs, and an unqualified ref carries no schema slot
                                        ;; for the lookup to match. Re-enabling needs the rewriter to attribute
                                        ;; bare refs to the connection's default schema before lookup. See gist
                                        ;; https://gist.github.com/escherize/721764240c300e995c54add2d71ff356 for the
                                        ;; repro and proposed approach.
                                        ;;
                                        ;; Re-enable when GHY-3580 lands: delete the `#_`, run the test.
                                        #_(mt/with-temp [:model/Card card
                                                         {:name          (str "ws-e2e-card-native-" run-id)
                                                          :database_id   (:id ws-db)
                                                          :dataset_query {:database (:id ws-db)
                                                                          :type     :native
                                                                          :native   {:query (format "SELECT * FROM %s"
                                                                                                    (sql.u/quote-name admin-driver :table output-table-name))}}}]
                                            (let [rows (try (set (mt/rows (mt/process-query (:dataset_query card))))
                                                            (catch Exception e [::exception-thrown e]))]
                                              (testing "native card query returns the transform output"
                                                (is (= #{[1 "a"] [2 "b"] [3 "c"]} rows)
                                                    "native card returns the rows the transform wrote to the isolation schema"))))
                                        (mt/with-temp [:model/Card card
                                                       {:name          (str "ws-e2e-card-native-" run-id)
                                                        :database_id   (:id ws-db)
                                                        :dataset_query {:database (:id ws-db)
                                                                        :type     :native
                                                                        :native   {:query (format "SELECT * FROM %s"
                                                                                                  (qualified-table-sql admin-driver
                                                                                                                       admin-details
                                                                                                                       main-schema
                                                                                                                       output-table-name))}}}]
                                          (let [rows (set (mt/rows (mt/process-query (:dataset_query card))))]
                                            (testing "native card query returns the transform output"
                                              (is (= #{[1 "a"] [2 "b"] [3 "c"]} rows)
                                                  "native card returns the rows the transform wrote to the isolation schema"))))))
                                    ;; --- Assertion: canonical-table-protection invariant (GHY-3513 item 4) ----
                                    ;; Pre-seeded canonical `main_schema.output-table-name` with rows A *before* workspace
                                    ;; provisioning (see `create-output-table!` call at the top of the test). The
                                    ;; transform writes its output (rows B = src's [1,a],[2,b],[3,c]) to the
                                    ;; canonical target name, which the transform-hook redirects to iso.<derived>.
                                    ;; The card reads above already verified workspace queries see rows B (remap
                                    ;; engaged). What's load-bearing for *this* assertion: the workspace transform
                                    ;; must NOT have mutated the canonical warehouse table. Probe it directly via
                                    ;; `admin-spec` (bypasses the QP and workspace mode entirely).
                                    (testing "the workspace transform does not mutate the canonical warehouse table"
                                      ;; Probe directly via admin perms (bypasses QP + workspace mode).
                                      (let [canonical-rows (read-canonical-rows admin-driver admin-spec admin-details
                                                                                main-schema output-table-name)]
                                        (is (= #{[99 "pre-existing"] [98 "still-pre-existing"]}
                                               canonical-rows)
                                            "canonical main_schema.output-table-name still has its pre-seeded rows; transform output went to iso.<derived> instead")))
                                    (testing "app db Table rows stay confined to the input schema after card run"
                                      (let [tables (t2/select :model/Table :db_id (:id ws-db) :active true)
                                            iso-tbl-schema (table-row-schema-value admin-driver isolation-schema)]
                                        (is (some #(and (= tbl-schema (:schema %))
                                                        (= src-name (:name %)))
                                                  tables)
                                            "the input-schema source table appears in the app db")
                                        (if (= :mysql admin-driver)
                                          (let [iso-warehouse-tables (->> (jdbc/query admin-spec
                                                                                      ["SELECT table_name FROM information_schema.tables WHERE table_schema = ?"
                                                                                       isolation-schema])
                                                                          (map :table_name)
                                                                          set)
                                                leaked (filter #(contains? iso-warehouse-tables (:name %)) tables)]
                                            (is (empty? leaked)
                                                (str "no app-db Table row should point at a table in the isolation DB " isolation-schema
                                                     " (leaked: " (pr-str (map :name leaked)) ")")))
                                          (is (= [] (filter #(= iso-tbl-schema (:schema %)) (map #(select-keys % [:schema :name]) tables)))
                                              "no app-db Table row points at the isolation schema"))))
                                    (testing "DELETE /api/transform/:id/table succeeds for the workspace user"
                                      (let [outcome (try (mt/user-http-request :crowberto :delete 204
                                                                               (format "transform/%d/table" (:id transform)))
                                                         ::ok
                                                         (catch Throwable t [::failed (ex-message t)]))]
                                        (is (= ::ok outcome)
                                            (str "deleting the transform output table failed; outcome=" (pr-str outcome))))))))))
                          (finally
                            ;; Turn workspace mode off (turned on by `load-sidecar-config!`
                            ;; above) and tear down the WorkspaceDatabase. The
                            ;; `:databases` initializer rewrote the `Database.details` to the workspace
                            ;; user's creds — but `destroy-workspace-isolation!` needs admin privileges
                            ;; (DROP DATABASE / DROP USER on MySQL, etc), so restore admin details first.
                            ;; `delete-workspace!` then tears down every database (any state, calls
                            ;; `destroy-workspace-isolation!`) before deleting the row, safe whether
                            ;; provision succeeded fully or partially.
                            (leave-workspace-mode!)
                            (t2/update! :model/Database :id (:id ws-db) {:details admin-details})
                            ;; Cleanup tries [[ws/delete-workspace!]] first. A failed warehouse
                            ;; teardown throws and keeps the workspace + rows for retry. For test
                            ;; cleanup we don't retry: fall back to force-clearing the rows so
                            ;; `mt/with-temp Database` cleanup can complete. Real fix for the
                            ;; Redshift destroy fragility is tracked separately.
                            (let [deleted? (try (ws/delete-workspace! ws-id)
                                                true
                                                (catch Throwable t
                                                  (log/warnf t "delete-workspace! left workspace %d behind; force-clearing WSD"
                                                             ws-id)
                                                  false))]
                              (when-not deleted?
                                (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)
                                (t2/delete! :model/Workspace :id ws-id)))))))
                    (finally
                      (try (drop-canonical-schema! admin-driver admin-spec admin-details main-schema src-name output-table-name)
                           (catch Throwable _ nil)))))))))))))

;; -----------------------------------------------------------------------------
;; Native transform that references a prior MBQL transform's canonical output table.
;;
;; Repro for the user-reported bug: on a workspace-mode child instance, given a
;; Transform A whose target is a canonical `(main_schema, t_a)` (which the
;; transform-hook redirects to iso.<derived>), a *native* Transform B whose SQL
;; references `main_schema.t_a` historically failed at the warehouse with
;; `relation does not exist`. Native transforms bypass the QP middleware
;; pipeline, so Phase 2's `apply-workspace-sql-remapping` never saw their SQL,
;; and the canonical name -- which exists only virtually, backed by the iso
;; copy -- reached the warehouse unrewritten.
;;
;; The fix wires `transforms-base.workspace-hooks/rewrite-native-sql-for-workspace`
;; into `transforms-base.query/run-query-transform!` so native transforms get
;; the same SQL rewrite the QP middleware applies to cards. This test asserts
;; that Transform B succeeds and reads the rows Transform A wrote to the iso
;; copy.
(deftest ^:synchronized native-transform-references-prior-canonical-output-test
  ;; Redshift omitted: `workspace-full-e2e-test` already fails on Redshift because
  ;; `describe-database` returns `{:tables #{}}` for the workspace user even though
  ;; the user has USAGE on the schema and SELECT on the tables (verified directly via
  ;; the same connection pool). The native-transform repro depends on sync seeing the
  ;; source table, so it inherits that failure mode. Investigation pending; unrelated
  ;; to the native-SQL-rewrite hook this test was written to cover.
  (mt/test-drivers #{:postgres :mysql}
    (with-committed-app-db-rows
      (mt/with-premium-features #{:workspaces :config-text-file}
        (testing "a native transform whose SQL references a prior MBQL transform's canonical target succeeds via the workspace SQL rewriter"
          (let [admin-driver  driver/*driver*
                admin-db      (mt/db)
                admin-details (:details admin-db)
                admin-spec    (admin-warehouse admin-driver admin-details)
                run-id        (random-suffix)
                main-schema   (canonical-schema-name admin-driver run-id admin-details)
                tbl-schema    (table-row-schema-value admin-driver main-schema)
                src-name      (str "x_input_" run-id)
                tgt-a-name    (str "t_a_" run-id)
                tgt-b-name    (str "t_b_" run-id)]
            (try
              (create-canonical-schema! admin-driver admin-spec admin-details main-schema)
              (create-source-table! admin-driver admin-spec admin-details main-schema src-name)
              (mt/with-temp [:model/Database ws-db {:engine  admin-driver
                                                    :details admin-details
                                                    :name    (str "ws-native-repro-" run-id)}]
                (let [{ws-id :id} (ws/create-workspace! {:name       (str "ws-native-repro-" run-id)
                                                         :creator_id (mt/user->id :crowberto)})]
                  (try
                    (add-database! ws-id (:id ws-db)
                                   [(workspace-input-schema admin-driver admin-details main-schema)])
                    (let [cfg-map  (ws.config/build-workspace-config ws-id)
                          yaml-str (ws.config/config->yaml cfg-map)
                          reparsed (yaml/parse-string yaml-str)]
                      (load-sidecar-config! reparsed)
                      (let [ws-db (t2/select-one :model/Database :id (:id ws-db))]
                        (mt/with-db ws-db
                          (sync/sync-database! (:id ws-db) {:scan :schema})
                          (let [src-table (t2/select-one :model/Table
                                                         :db_id  (:id ws-db)
                                                         :schema tbl-schema
                                                         :name   src-name)
                                _         (is (some? src-table) "input source table is synced")
                                mp        (mt/metadata-provider)
                                mbql-q    (lib/query mp (lib.metadata/table mp (:id src-table)))]
                            ;; Transform A: MBQL -> writes to canonical (main_schema, t_a).
                            ;; Hook redirects target to iso.<derived> and records a TableRemapping
                            ;; for the canonical (main_schema, t_a) pair.
                            (mt/with-temp [:model/Transform transform-a
                                           {:name   (str "transform-a-" run-id)
                                            :source {:type :query :query mbql-q}
                                            :target {:type   :table
                                                     :schema main-schema
                                                     :name   tgt-a-name}}]
                              (transforms.execute/execute! transform-a {:run-method :manual})
                              (testing "transform A produced a remap row for its canonical target"
                                (let [{from-db :db from-schema :schema from-table :table}
                                      (ws.table-remapping/spec-for-table
                                       ws-db {:name tgt-a-name :schema main-schema})]
                                  (is (some? (t2/select-one :model/TableRemapping
                                                            :database_id     (:id ws-db)
                                                            :from_db         from-db
                                                            :from_schema     from-schema
                                                            :from_table_name from-table))
                                      "MBQL transform A's canonical target became a remap row")))
                              ;; Transform B: native SQL referencing the canonical name of A's
                              ;; output. Pre-fix, this would fail at the warehouse with
                              ;; `relation does not exist`. Post-fix, `rewrite-native-sql-for-workspace`
                              ;; substitutes the iso table name before driver/run-transform!.
                              (let [native-sql (format "SELECT count(*) AS n FROM %s"
                                                       (qualified-table-sql admin-driver admin-details main-schema tgt-a-name))]
                                (mt/with-temp [:model/Transform transform-b
                                               {:name   (str "transform-b-" run-id)
                                                :source {:type  :query
                                                         :query (lib/native-query mp native-sql)}
                                                :target {:type   :table
                                                         :schema main-schema
                                                         :name   tgt-b-name}}]
                                  (testing "native transform B referencing A's canonical output runs without warehouse error"
                                    (let [outcome (try (transforms.execute/execute! transform-b {:run-method :manual})
                                                       :ok
                                                       (catch Throwable t
                                                         [::failed (ex-message t)]))]
                                      (is (= :ok outcome)
                                          (str "native transform B failed; outcome=" (pr-str outcome)))))
                                  (testing "B's iso output table contains the count of A's source rows"
                                    ;; Iso namespace lives at `:to_schema` (schema-having drivers) or
                                    ;; `:to_db` (MySQL); pruning empty-string sentinels picks the right one.
                                    (let [{from-db :db from-schema :schema from-table :table}
                                          (ws.table-remapping/spec-for-table
                                           ws-db {:name tgt-b-name :schema main-schema})
                                          b-row (t2/select-one :model/TableRemapping
                                                               :database_id     (:id ws-db)
                                                               :from_db         from-db
                                                               :from_schema     from-schema
                                                               :from_table_name from-table)
                                          b-to-table  (:to_table_name b-row)
                                          b-iso-spec  (ws.table-remapping/prune-no-level
                                                       {:db     (:to_db b-row)
                                                        :schema (:to_schema b-row)})
                                          iso-namespace (or (:schema b-iso-spec) (:db b-iso-spec))
                                          rows (jdbc/query admin-spec
                                                           [(format "SELECT n FROM %s"
                                                                    (qualified-table-sql admin-driver admin-details iso-namespace b-to-table))])]
                                      (is (= [{:n 3}] (vec rows))
                                          "B's iso output reflects rewriter routing B's SELECT to A's iso table"))))))))))
                    (finally
                      (t2/update! :model/Database :id (:id ws-db) {:details admin-details})
                      (try (ws/delete-workspace! ws-id)
                           (catch Throwable t
                             (log/warn t "delete-workspace! failed during native-transform repro cleanup")))
                      (leave-workspace-mode!)))))
              (finally
                (try (drop-canonical-schema! admin-driver admin-spec admin-details main-schema src-name tgt-a-name)
                     (catch Throwable _ nil))
                (try (jdbc/execute! admin-spec
                                    [(format "DROP TABLE IF EXISTS %s"
                                             (qualified-table-sql admin-driver admin-details main-schema tgt-b-name))])
                     (catch Throwable _ nil))))))))))

(deftest ^:synchronized failed-transform-run-leaves-remapping-state-unchanged-test
  (mt/test-drivers #{:postgres :mysql}
    (with-committed-app-db-rows
      (mt/with-premium-features #{:workspaces :config-text-file}
        (testing "a transform run that fails at the warehouse leaves the TableRemapping rows as they were"
          (let [admin-driver  driver/*driver*
                admin-db      (mt/db)
                admin-details (:details admin-db)
                admin-spec    (admin-warehouse admin-driver admin-details)
                run-id        (random-suffix)
                main-schema   (canonical-schema-name admin-driver run-id admin-details)
                tbl-schema    (table-row-schema-value admin-driver main-schema)
                src-name      (str "x_input_" run-id)
                tgt-name      (str "t_ok_" run-id)
                new-tgt-name  (str "t_new_" run-id)]
            (try
              (create-canonical-schema! admin-driver admin-spec admin-details main-schema)
              (create-source-table! admin-driver admin-spec admin-details main-schema src-name)
              (mt/with-temp [:model/Database ws-db {:engine  admin-driver
                                                    :details admin-details
                                                    :name    (str "ws-failed-run-" run-id)}]
                (let [{ws-id :id} (ws/create-workspace! {:name       (str "ws-failed-run-" run-id)
                                                         :creator_id (mt/user->id :crowberto)})]
                  (try
                    (add-database! ws-id (:id ws-db)
                                   [(workspace-input-schema admin-driver admin-details main-schema)])
                    (load-sidecar-config!
                     (yaml/parse-string (ws.config/config->yaml (ws.config/build-workspace-config ws-id))))
                    (let [ws-db (t2/select-one :model/Database :id (:id ws-db))]
                      (mt/with-db ws-db
                        (sync/sync-database! (:id ws-db) {:scan :schema})
                        (let [src-table   (t2/select-one :model/Table :db_id (:id ws-db) :schema tbl-schema :name src-name)
                              mp          (mt/metadata-provider)
                              failing-q   (lib/native-query mp (format "SELECT * FROM %s"
                                                                       (qualified-table-sql admin-driver admin-details
                                                                                            main-schema (str "missing_" run-id))))
                              remap-rows  #(t2/select :model/TableRemapping :database_id (:id ws-db))
                              run-failed? (fn [transform]
                                            (try (transforms.execute/execute! transform {:run-method :manual})
                                                 false
                                                 (catch Throwable _ true)))]
                          (is (some? src-table) "input source table is synced")
                          (mt/with-temp [:model/Transform ok-transform
                                         {:name   (str "transform-ok-" run-id)
                                          :source {:type :query :query (lib/query mp (lib.metadata/table mp (:id src-table)))}
                                          :target {:type :table :schema main-schema :name tgt-name}}
                                         :model/Transform new-target-transform
                                         {:name   (str "transform-new-" run-id)
                                          :source {:type :query :query failing-q}
                                          :target {:type :table :schema main-schema :name new-tgt-name}}]
                            (transforms.execute/execute! ok-transform {:run-method :manual})
                            (let [after-success (remap-rows)]
                              (is (= 1 (count after-success)) "the successful run recorded its remapping")
                              (testing "a failed run on a target with no remapping records none"
                                (is (run-failed? new-target-transform))
                                (is (= :failed (t2/select-one-fn :status :model/TransformRun
                                                                 :transform_id (:id new-target-transform)))
                                    "the run was booked and then failed at the warehouse")
                                (is (= after-success (remap-rows))))
                              (testing "a failed run on a target an earlier run remapped keeps that row as it was"
                                (t2/update! :model/Transform :id (:id ok-transform) {:source {:type :query :query failing-q}})
                                (is (run-failed? (t2/select-one :model/Transform :id (:id ok-transform))))
                                (is (= after-success (remap-rows))))
                              (testing "the main table still reads the earlier run's output"
                                (let [tgt-table (t2/select-one :model/Table :db_id (:id ws-db) :schema tbl-schema :name tgt-name)]
                                  (is (= 3 (count (mt/rows (qp/process-query
                                                            (lib/query mp (lib.metadata/table mp (:id tgt-table)))))))))))))))
                    (finally
                      (leave-workspace-mode!)
                      (t2/update! :model/Database :id (:id ws-db) {:details admin-details})
                      ;; If the teardown fails, force-clear the rows, as [[workspace-full-e2e-test]] does, so the
                      ;; `with-temp` Database cleanup is not refused for active workspace_database rows.
                      (let [deleted? (try (ws/delete-workspace! ws-id)
                                          true
                                          (catch Throwable t
                                            (log/warnf t "delete-workspace! left workspace %d behind; force-clearing WSD"
                                                       ws-id)
                                            false))]
                        (when-not deleted?
                          (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)
                          (t2/delete! :model/Workspace :id ws-id)))))))
              (finally
                (try (drop-canonical-schema! admin-driver admin-spec admin-details main-schema src-name tgt-name)
                     (catch Throwable _ nil))))))))))

(comment
  (workspace-full-e2e-test))

(deftest input-schemas-sync-literally-test
  (mt/test-driver :postgres
    (testing "the child syncs an input schema whose name contains pattern syntax, and no schema it only resembles"
      (let [admin-details (:details (mt/db))
            admin-spec    (admin-warehouse :postgres admin-details)
            run-id        (random-suffix)
            plus-schema   (str "a+b_" run-id)
            dot-schema    (str "sales.v2_" run-id)
            ;; what `a+b_…` and `sales.v2_…` match when read as regex source
            near-misses   [(str "ab_" run-id) (str "salesXv2_" run-id)]
            all-schemas   (into [plus-schema dot-schema] near-misses)]
        (try
          (doseq [schema all-schemas]
            (create-canonical-schema! :postgres admin-spec admin-details schema)
            (jdbc/execute! admin-spec [(format "CREATE TABLE %s (id INT)" (sql.u/quote-name :postgres :table schema "t"))]))
          (mt/with-temp [:model/Workspace {ws-id :id} {:name       (str "ws-literal-" run-id)
                                                       :creator_id (mt/user->id :crowberto)}
                         :model/WorkspaceDatabase _ {:workspace_id     ws-id
                                                     :database_id      (mt/id)
                                                     :database_details {}
                                                     :output_namespace (str "mb__isolation_" run-id)
                                                     :input_schemas    [plus-schema dot-schema]
                                                     :status           :provisioned}]
            (let [child-details (->> (ws.config/build-workspace-config ws-id) :config :databases
                                     (u/seek #(= (:name (mt/db)) (:name %)))
                                     :details)]
              (mt/with-temp [:model/Database child-db {:engine :postgres :details child-details}]
                (sync/sync-database! (:id child-db) {:scan :schema})
                (is (= #{plus-schema dot-schema}
                       (t2/select-fn-set :schema :model/Table :db_id (:id child-db) :active true))))))
          (finally
            (doseq [schema all-schemas]
              (try (jdbc/execute! admin-spec [(format "DROP SCHEMA IF EXISTS %s CASCADE"
                                                      (sql.u/quote-name :postgres :schema schema))])
                   (catch Throwable _ nil)))))))))

(comment
  (workspace-full-e2e-test))

;;; ------------------------------------------- Metadata copy over HTTP -------------------------------------------
;;
;; A workspace's Metabase whose first metadata is a copy from another Metabase, over real HTTP, as an app carries it:
;; the app asks the receiver for a request, sends it to the sender, and gives the answer to the receiver, while the
;; answer has `more`.
;;
;; Both sides are this process. The sender is its Database for the warehouse, synced (with fingerprints) before
;; workspace mode starts. The receiver is a second Database row, in workspace mode, which Metabase never
;; syncs itself. Both are in one app DB, so they cannot have one name: the test puts the sender's name in each
;; request, which a deployment does not need.

(defn- do-with-admin-api-key!
  "Call `f` with an admin API key of this process, and delete the key after."
  [f]
  (let [key-name (str "metadata-seed-e2e-" (random-suffix))
        api-key  (:unmasked_key (mt/user-http-request :crowberto :post 200 "api-key"
                                                      {:group_id (:id (perms/admin-group)) :name key-name}))]
    (try
      (f api-key)
      (finally
        (t2/delete! :model/ApiKey :name key-name)))))

(defn- post-metadata!
  "POST the JSON `body` to this process's `/api/warehouse/metadata/<route>` as a real HTTP request, as the app does,
  and return the status and the decoded body."
  [api-key route body]
  (let [{:keys [status body]} (http/post (str "http://localhost:" (server.instance/server-port)
                                              "/api/warehouse/metadata/" route)
                                         {:headers          {"x-api-key" api-key}
                                          :content-type     :json
                                          :body             (json/encode body)
                                          :as               :string
                                          :throw-exceptions false})]
    {:status status :body (if (= 200 status) (json/decode+kw body) body)}))

(defn- seed-over-http!
  "Seed the receiver's Database `receiver-id` from the sender's Database named `sender-name` as the app does. Returns
  the HTTP statuses, the number of rounds and the summed counts, and the error body of a call that failed. Both
  Databases are in one app DB here, where two cannot have one name, so the request is sent with the sender's name and
  the answer gets the name of the request back."
  [api-key sender-name receiver-id]
  (loop [rounds 1 statuses [] counts {}]
    (let [request  (post-metadata! api-key "request" {:database_id receiver-id})
          answer   (when (= 200 (:status request))
                     (post-metadata! api-key "changes" (assoc (:body request) :database sender-name)))
          applied  (when (= 200 (:status answer))
                     (post-metadata! api-key "apply" {:database_id receiver-id
                                                      :response    (assoc (:body answer)
                                                                          :database (:database (:body request)))}))
          statuses (into statuses (keep :status) [request answer applied])
          counts   (merge-with + counts (get-in applied [:body :counts]))]
      (cond
        (not= 200 (:status applied))   {:statuses statuses
                                        :error    (some #(when (not= 200 (:status %)) (:body %))
                                                        [request answer applied])}
        (not (:more (:body applied)))     {:statuses statuses :rounds rounds :counts counts}
        (not (:progress (:body applied))) {:statuses statuses :error "the copy makes no progress"}
        (> rounds 50)                     {:statuses statuses :error "the copy does not end"}
        :else                             (recur (inc rounds) statuses counts)))))

(defn- do-with-sender-and-receiver-of-a-workspace!
  "Set up a warehouse schema with a source table and a pre-existing output table, a sender Database synced from it,
  and a receiver Database of a workspace of it, then call `f` with a map of them. Tears it all down after."
  [f]
  (let [admin-driver  driver/*driver*
        admin-details (:details (mt/db))
        admin-spec    (admin-warehouse admin-driver admin-details)
        run-id        (random-suffix)
        main-schema   (canonical-schema-name admin-driver run-id admin-details)
        src-name      (str "x_input_" run-id)
        out-name      (str "t_out_" run-id)]
    (try
      (create-canonical-schema! admin-driver admin-spec admin-details main-schema)
      (create-source-table! admin-driver admin-spec admin-details main-schema src-name)
      (create-output-table! admin-driver admin-spec admin-details main-schema out-name
                            [[99 "pre-existing"] [98 "still-pre-existing"]])
      (mt/with-temp [:model/Database sender-db   {:engine  admin-driver
                                                  :details admin-details
                                                  :name    (str "seed-sender-" run-id)}
                     :model/Database receiver-db {:engine              admin-driver
                                                  :details             admin-details
                                                  :name                (str "seed-receiver-" run-id)
                                                  :initial_sync_status "incomplete"}]
        ;; the sender reads the warehouse while this process is not in workspace mode
        (sync/sync-database! (:id sender-db))
        (let [{ws-id :id} (ws/create-workspace! {:name       (str "seed-" run-id)
                                                 :creator_id (mt/user->id :crowberto)})]
          (try
            (add-database! ws-id (:id receiver-db) [(workspace-input-schema admin-driver admin-details main-schema)])
            ;; a receiver starts no sync of its own while it is seeded
            (mt/with-temporary-setting-values [config-from-file-sync-databases false]
              (load-sidecar-config!
               (yaml/parse-string (ws.config/config->yaml (ws.config/build-workspace-config ws-id)))))
            (f {:sender-name (:name sender-db)
                :sender      (:id sender-db)
                :receiver    (:id receiver-db)
                :main-schema main-schema
                :tbl-schema  (table-row-schema-value admin-driver main-schema)
                :src-name    src-name
                :out-name    out-name})
            (finally
              (leave-workspace-mode!)
              (t2/update! :model/Database :id (:id receiver-db) {:details admin-details})
              (try (ws/delete-workspace! ws-id)
                   (catch Throwable t
                     (log/warn t "delete-workspace! failed during the metadata seed test cleanup")))))))
      (finally
        (try (drop-canonical-schema! admin-driver admin-spec admin-details main-schema src-name out-name)
             (catch Throwable _ nil))))))

(deftest ^:synchronized workspace-database-is-seeded-over-http-test
  (mt/test-drivers #{:postgres :mysql}
    ;; the web server answers on its own threads, so the rows of this test must be committed
    (with-committed-app-db-rows
      (mt/with-premium-features #{:workspaces :config-text-file :transforms-basic :hosting}
        (do-with-admin-api-key!
         (fn [api-key]
           (do-with-sender-and-receiver-of-a-workspace!
            (fn [{:keys [sender-name sender receiver main-schema tbl-schema src-name out-name]}]
              (let [table     (fn [db-id table-name]
                                (t2/select-one :model/Table :db_id db-id :schema tbl-schema :name table-name
                                               :active true))
                    field     (fn [db-id table-name field-name]
                                (t2/select-one :model/Field :table_id (:id (table db-id table-name)) :name field-name))
                    rows      (fn [table-name]
                                (mt/with-db (t2/select-one :model/Database :id receiver)
                                  (try
                                    (let [mp       (mt/metadata-provider)
                                          table-id (:id (table receiver table-name))]
                                      (set (mt/rows (mt/process-query (lib/query mp (lib.metadata/table mp table-id))))))
                                    (catch Throwable t [::failed (ex-message t)]))))
                    seed!     #(seed-over-http! api-key sender-name receiver)
                    canonical #{[99 "pre-existing"] [98 "still-pre-existing"]}
                    written   #{[1 "a"] [2 "b"] [3 "c"]}]
                (testing "the receiver has no Tables before the seed, so the Tables it has after come from the seed"
                  (is (zero? (t2/count :model/Table :db_id receiver))))
                (testing "the seed gives the receiver the sender's Tables, Fields and fingerprints, over HTTP"
                  (let [{:keys [statuses error counts]} (seed!)]
                    (is (nil? error))
                    (is (every? #{200} statuses))
                    (is (=? {:tables_inserted pos-int?} counts)))
                  (is (some? (table receiver src-name)))
                  (is (some? (:fingerprint (field sender src-name "v"))))
                  (is (= (:fingerprint (field sender src-name "v")) (:fingerprint (field receiver src-name "v"))))
                  (is (= "complete" (t2/select-one-fn :initial_sync_status :model/Database :id receiver))))
                (testing "the receiver's workspace login reads a seeded Table"
                  (is (= canonical (rows out-name))))
                (testing "only the Tables of the workspace's input schemas: the request sends its schema filter"
                  (is (= #{tbl-schema} (t2/select-fn-set :schema :model/Table :db_id receiver :active true))))
                (testing "a second seed takes one round and writes nothing"
                  (is (=? {:rounds 1
                           :counts {:tables_inserted      0 :tables_updated       0 :tables_retired 0
                                    :fields_inserted      0 :fields_updated       0 :fields_retired 0
                                    :link_tables_updated  0 :fks_changed          0
                                    :stats_tables_updated 0 :field_values_updated 0}}
                          (seed!))))
                (mt/with-db (t2/select-one :model/Database :id receiver)
                  (let [mp (mt/metadata-provider)]
                    (mt/with-temp [:model/Transform transform
                                   {:name   (str "transform-" out-name)
                                    :source {:type  :query
                                             :query (lib/query mp (lib.metadata/table mp (:id (table receiver
                                                                                                     src-name))))}
                                    :target {:type :table :schema main-schema :name out-name}}]
                      (testing "a transform run on a seeded Table writes its copy, read under the canonical name"
                        (transforms.execute/execute! transform {:run-method :manual})
                        (is (some? (ws.table-remapping/workspace-remap-schema+name
                                    receiver {:schema tbl-schema :name out-name})))
                        (is (= written (rows out-name))))))))))))))))
