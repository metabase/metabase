(ns ^:mb/driver-tests metabase.driver.postgres.workspace-revoke-test
  "Tests for the Postgres workspace revoke against a real warehouse of its own, whose database, roles and workspace ids
  are unique to the run. The admin connection's login is not a superuser."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]))

(set! *warn-on-reflection* true)

(defn- exec! [spec sqls]
  (doseq [sql sqls]
    (jdbc/execute! spec [sql])))

(defn- superuser-details [db-name]
  (mt/dbdef->connection-details :postgres :db {:database-name db-name}))

(defn- spec-for [details]
  (sql-jdbc.conn/connection-details->spec :postgres details))

(defn- drop-role-if-exists! [spec role]
  (when (seq (jdbc/query spec ["SELECT 1 FROM pg_roles WHERE rolname = ?" role]))
    (exec! spec [(format "DROP OWNED BY \"%s\"" role) (format "DROP ROLE \"%s\"" role)])))

(defn- do-with-warehouse!
  "Calls `(f env)` in a fresh database with a run-unique name. `env` holds `:spec` (the superuser's), `:database` (Lib
  metadata of a Database whose admin connection logs in as `:admin`, a login that is not a superuser and is a member of
  `:etl`), `:etl`, `:other` (a role the admin login is not a member of), `:workspace-id` (a run-unique id), and
  `:db-name`. Closes the Database's connection pools and drops the database and every role it made, the workspace
  user's included."
  [f]
  (mt/test-driver :postgres
    (mt/with-premium-features #{:workspaces}
      (let [run          (str/replace (str (random-uuid)) #"-.*" "")
            db-name      (str "t4_revoke_" run)
            admin        {:user (str "t4_prov_" run) :password "T4ProvisionerPassw0rd"}
            etl          (str "t4_etl_" run)
            other        (str "t4_other_" run)
            workspace-id (+ 4000000 (rand-int 1000000))
            ;; named once the app DB is set up, which the user name's instance slug reads
            workspace-user (volatile! nil)
            maintenance  (spec-for (superuser-details "postgres"))]
        (tx/drop-if-exists-and-create-db! :postgres db-name)
        (try
          (let [spec (spec-for (superuser-details db-name))]
            (exec! spec ["REVOKE CREATE ON SCHEMA public FROM PUBLIC"
                         (format "CREATE ROLE %s LOGIN CREATEROLE PASSWORD '%s'" (:user admin) (:password admin))
                         (format "GRANT CREATE ON DATABASE %s TO %s" db-name (:user admin))
                         (format "CREATE ROLE %s NOLOGIN" etl)
                         (format "GRANT %s TO %s" etl (:user admin))
                         (format "CREATE ROLE %s NOLOGIN" other)])
            (mt/with-temp [:model/Database {db-id :id} {:engine        :postgres
                                                        :details       (superuser-details db-name)
                                                        :admin_details admin}]
              (try
                (mt/with-dynamic-fn-redefs [postgres/connectable-databases (constantly [db-name])]
                  (f {:spec         spec
                      :database     (driver.u/lib-database db-id)
                      :db-name      db-name
                      :admin        (:user admin)
                      :etl          etl
                      :other        other
                      :workspace-id workspace-id}))
                (finally
                  (vreset! workspace-user (driver.u/workspace-isolation-user-name {:id workspace-id}))
                  (sql-jdbc.conn/invalidate-pool-for-db! db-id)))))
          (finally
            (jdbc/execute! maintenance [(str "DROP DATABASE IF EXISTS " db-name " WITH (FORCE)")] {:transaction? false})
            (doseq [role (remove nil? [@workspace-user (:user admin) etl other])]
              (drop-role-if-exists! maintenance role))))))))

(defn- workspace-with-details [database id]
  (let [workspace {:id id, :name (str "wsd-" id)}]
    (merge workspace (driver.conn/with-admin-connection
                       (driver/workspace-isolation-details :postgres database workspace)))))

(defn- provisioning [f]
  (driver.conn/with-admin-connection (f)))

(defn- provisioned!
  "A workspace, inited, with read access to `schemas`, as the admin login."
  [{:keys [database workspace-id]} schemas]
  (let [workspace (workspace-with-details database workspace-id)]
    (provisioning #(driver/init-workspace-isolation! :postgres database workspace))
    (provisioning #(driver/grant-workspace-read-access! :postgres database workspace schemas))
    workspace))

(defn- as-workspace-user
  "Runs the query `sql` as the workspace user; returns the rows or the error message."
  [{:keys [db-name]} workspace sql]
  (try
    (jdbc/query (spec-for (merge (superuser-details db-name) (:database_details workspace))) [sql])
    (catch java.sql.SQLException e
      (ex-message e))))

(defn- revoke-outcome!
  "Revokes `schemas` as the admin login; returns nil, or the message of what it threw."
  [{:keys [database]} workspace schemas]
  (try
    (provisioning #(driver/revoke-workspace-read-access! :postgres database workspace schemas))
    (catch Exception e
      (ex-message e))))

(defn- destroy! [{:keys [database]} workspace]
  (provisioning #(driver/destroy-workspace-isolation! :postgres database workspace)))

(deftest revoke-takes-back-a-table-named-star-test
  (do-with-warehouse!
   (fn [{:keys [spec etl] :as env}]
     (exec! spec [(format "CREATE SCHEMA plain AUTHORIZATION %s" etl)
                  (format "CREATE SCHEMA star AUTHORIZATION %s" etl)
                  (format (str "SET ROLE %s; CREATE TABLE plain.t (id int); INSERT INTO plain.t VALUES (1); "
                               "CREATE TABLE star.\"*\" (id int); INSERT INTO star.\"*\" VALUES (1); RESET ROLE")
                          etl)])
     (let [workspace (provisioned! env ["plain" "star"])]
       (try
         (testing "premise: the workspace user reads both tables"
           (is (= [{:id 1}] (as-workspace-user env workspace "SELECT id FROM plain.t")))
           (is (= [{:id 1}] (as-workspace-user env workspace "SELECT id FROM star.\"*\""))))
         (testing "control: revoke returns for a schema whose table is named t"
           (is (nil? (revoke-outcome! env workspace ["plain"])))
           (is (str/includes? (as-workspace-user env workspace "SELECT id FROM plain.t") "permission denied")))
         (testing "revoke returns for a schema whose table is named *, and the user no longer reads it"
           (is (nil? (revoke-outcome! env workspace ["star"])))
           (is (str/includes? (pr-str (as-workspace-user env workspace "SELECT id FROM star.\"*\"")) "permission denied")))
         (finally
           (destroy! env workspace)))))))

(deftest revoke-takes-back-a-grant-on-a-column-named-star-test
  (do-with-warehouse!
   (fn [{:keys [spec etl] :as env}]
     (exec! spec [(format "CREATE SCHEMA plaincol AUTHORIZATION %s" etl)
                  (format "CREATE SCHEMA starcol AUTHORIZATION %s" etl)
                  (format (str "SET ROLE %s; CREATE TABLE plaincol.c (x int); INSERT INTO plaincol.c VALUES (1); "
                               "CREATE TABLE starcol.c (\"*\" int); INSERT INTO starcol.c VALUES (1); RESET ROLE")
                          etl)])
     (let [workspace (provisioned! env ["plaincol" "starcol"])
           user      (-> workspace :database_details :user)]
       ;; the input owner swaps each table-level SELECT for a column-level one, so only the column REVOKE can take it
       (exec! spec [(format (str "SET ROLE %1$s; "
                                 "REVOKE SELECT ON plaincol.c FROM \"%2$s\"; GRANT SELECT (x) ON plaincol.c TO \"%2$s\"; "
                                 "REVOKE SELECT ON starcol.c FROM \"%2$s\"; GRANT SELECT (\"*\") ON starcol.c TO \"%2$s\"; "
                                 "RESET ROLE")
                            etl user)])
       (try
         (testing "premise: the workspace user reads both columns"
           (is (= [{:x 1}] (as-workspace-user env workspace "SELECT x FROM plaincol.c")))
           (is (= [{:* 1}] (as-workspace-user env workspace "SELECT \"*\" FROM starcol.c"))))
         (testing "control: revoke returns for a column grant on a column named x"
           (is (nil? (revoke-outcome! env workspace ["plaincol"])))
           (is (str/includes? (as-workspace-user env workspace "SELECT x FROM plaincol.c") "permission denied")))
         (testing "revoke returns for a column grant on a column named *, and the user no longer reads it"
           (is (nil? (revoke-outcome! env workspace ["starcol"])))
           (is (str/includes? (pr-str (as-workspace-user env workspace "SELECT \"*\" FROM starcol.c")) "permission denied")))
         (finally
           (destroy! env workspace)))))))

(deftest revoke-refusal-names-the-grantor-test
  (do-with-warehouse!
   (fn [{:keys [spec etl other admin] :as env}]
     (exec! spec [(format "CREATE SCHEMA sales AUTHORIZATION %s" etl)
                  (format (str "SET ROLE %1$s; CREATE TABLE sales.orders (id int); INSERT INTO sales.orders VALUES (1); "
                               "GRANT USAGE ON SCHEMA sales TO %2$s; GRANT SELECT ON sales.orders TO %2$s WITH GRANT OPTION; "
                               "RESET ROLE")
                          etl other)])
     (let [workspace (provisioned! env ["sales"])
           user      (-> workspace :database_details :user)
           statement (format "REVOKE SELECT ON TABLE \"sales\".\"orders\" FROM \"%s\"" user)]
       (exec! spec [(format "SET ROLE %s; GRANT SELECT ON sales.orders TO \"%s\"; RESET ROLE" other user)])
       (try
         (is (= [{:rolsuper false}] (jdbc/query spec ["SELECT rolsuper FROM pg_roles WHERE rolname = ?" admin]))
             "premise: the admin login is not a superuser")
         (testing "revoke throws a 412 that names the other role beside the statement it must run"
           (let [e (is (thrown? clojure.lang.ExceptionInfo
                                (provisioning #(driver/revoke-workspace-read-access! :postgres (:database env) workspace
                                                                                     ["sales"]))))]
             (is (= 412 (:status-code (ex-data e))))
             (is (str/includes? (ex-message e) (format "as \"%s\": %s" other statement)))))
         (testing "control: once the other role runs that statement, revoke returns and the user no longer reads"
           (exec! spec [(format "SET ROLE %s; %s; RESET ROLE" other statement)])
           (is (nil? (revoke-outcome! env workspace ["sales"])))
           (is (str/includes? (pr-str (as-workspace-user env workspace "SELECT id FROM sales.orders")) "permission denied")))
         (finally
           (destroy! env workspace)))))))
