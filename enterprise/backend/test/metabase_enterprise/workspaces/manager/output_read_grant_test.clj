(ns ^:mb/driver-tests metabase-enterprise.workspaces.manager.output-read-grant-test
  "The login of one workspace (A) reads the output namespace of another workspace (B) on the same warehouse Database,
  through `driver/grant-workspace-read-access!`, including the tables that B's user makes after the grant, as a
  transform run of B would."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.manager.core :as ws]
   [metabase.driver :as driver]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- drivers
  "The drivers with workspaces, and H2, which reports no `:workspace` feature but implements the workspace methods that
  the dev and test setups use."
  []
  (conj (set (mt/normal-drivers-with-feature :workspace)) :h2))

(defn- workspace
  "A workspace map with its isolation details, as provisioning builds it before init."
  [driver database]
  (let [w {:id (+ 100000 (rand-int 800000)) :name "output-read-grant"}]
    (merge w (driver/workspace-isolation-details driver database w))))

(defn- init!
  "Init as provisioning does: the workspace, then its read grant on no input schema. PostgreSQL and Redshift init refuse
  a cluster where PUBLIC can create objects, which the shared test clusters allow."
  [driver database w]
  (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
    (if (= :redshift driver)
      (with-redefs-fn {(requiring-resolve 'metabase.driver.redshift/check-no-public-create-in-cluster!) (constantly nil)}
        #(driver/init-workspace-isolation! driver database w))
      (driver/init-workspace-isolation! driver database w)))
  (driver/grant-workspace-read-access! driver database w []))

(defn- destroy! [driver database w]
  (try (driver/destroy-workspace-isolation! driver database w)
       (catch Throwable t
         (log/warnf t "destroy-workspace-isolation! failed for %s during cleanup" driver))))

(defn- spec
  "An unpooled JDBC spec that logs in with `login-details`, the `:database_details` of a workspace."
  [driver database login-details]
  (sql-jdbc.conn/connection-details->spec driver (merge (:details database) login-details)))

(defn- qualified [driver b table-name]
  (sql.u/quote-name driver :table (:schema b) table-name))

(defn- make-table!
  "As B's user, make table `table-name` in B's output namespace with two rows."
  [driver database b table-name]
  (let [b-spec (spec driver database (:database_details b))]
    (jdbc/execute! b-spec [(str "CREATE TABLE " (qualified driver b table-name) " (id INT, v VARCHAR(8))"
                                (when (= :clickhouse driver) " ENGINE = MergeTree() ORDER BY id"))])
    (jdbc/execute! b-spec [(str "INSERT INTO " (qualified driver b table-name) " VALUES (1, 'a'), (2, 'b')")])))

(defn- select-rows [driver spec b table-name]
  (jdbc/query spec [(str "SELECT id, v FROM " (qualified driver b table-name) " ORDER BY id")]))

(def ^:private rows [{:id 1 :v "a"} {:id 2 :v "b"}])

(defn- listed-tables
  "`[schema name]` of each table in the driver's own listing. The Redshift test extensions replace that listing with one
  that keeps only the tables named after the test dataset; this turns the replacement off."
  [driver database]
  (with-bindings* (if (= :redshift driver)
                    {(requiring-resolve 'metabase.test.data.redshift/*override-describe-database-to-filter-by-db-name?*)
                     false}
                    {})
    (fn []
      (into #{}
            (map (fn [{:keys [schema name]}] [(u/lower-case-en (str schema)) (u/lower-case-en name)]))
            (:tables (driver/describe-database driver database))))))

(defn- lists-t1?
  "Whether the driver's listing, which sync uses, returns B's `t1` for a Database that logs in as A. The listing leaves
  out every workspace isolation schema, and a test Database can have a schema filter of its own; both are lifted here, to
  see what the login itself may list."
  [driver database a b]
  (mt/with-dynamic-fn-redefs [driver.u/workspace-isolated-schema? (constantly false)]
    (mt/with-temp [:model/Database db {:engine  driver
                                       :details (-> (:details database)
                                                    (dissoc :schema-filters-type :schema-filters-patterns)
                                                    (merge (:database_details a)))}]
      (contains? (listed-tables driver (driver.u/lib-database (:id db)))
                 [(u/lower-case-en (:schema b)) "t1"]))))

(defn- do-with-two-workspaces!
  "Provision workspaces A and B on the test Database, call `(f database a b)`, and tear down what is left of them."
  [f]
  (let [driver   driver/*driver*
        database (mt/db)
        a        (workspace driver database)
        b        (workspace driver database)]
    (try
      (init! driver database a)
      (init! driver database b)
      (f database a b)
      (finally
        (destroy! driver database b)
        (destroy! driver database a)))))

(deftest ^:synchronized grant-covers-a-later-table-of-the-other-workspace-test
  (mt/test-drivers (drivers)
    (do-with-two-workspaces!
     (fn [database a b]
       (let [driver driver/*driver*]
         (mt/with-temp [:model/Database a-db {:engine driver :details (merge (:details database) (:database_details a))}]
           (sql-jdbc.execute/do-with-connection-with-options
            driver (driver.u/lib-database (:id a-db)) nil
            (fn [^java.sql.Connection conn]
              ;; this session of A is open before the grant
              (jdbc/query {:connection conn} ["SELECT 1"])
              (driver/grant-workspace-read-access! driver database a [(:schema b)])
              (make-table! driver database b "t1")
              (testing "a new session of A reads the table that B's user made after the grant"
                (is (= rows (select-rows driver (spec driver database (:database_details a)) b "t1"))))
              (testing "a session of A that was open before the grant reads it too"
                (is (= rows (select-rows driver {:connection conn} b "t1")))))))
         (testing "the listing for A's login returns the table"
           (is (lists-t1? driver database a b))))))))

(deftest ^:synchronized grant-covers-earlier-and-later-tables-of-the-other-workspace-test
  (testing "a grant on an output schema that already holds a table of its workspace's user"
    (mt/test-drivers (drivers)
      (do-with-two-workspaces!
       (fn [database a b]
         (let [driver driver/*driver*
               a-spec (spec driver database (:database_details a))]
           (make-table! driver database b "t0")
           (driver/grant-workspace-read-access! driver database a [(:schema b)])
           (make-table! driver database b "t1")
           (testing "A reads the table that B's user made before the grant"
             (is (= rows (select-rows driver a-spec b "t0"))))
           (testing "A reads the table that B's user made after the grant"
             (is (= rows (select-rows driver a-spec b "t1"))))
           (when (#{:postgres :redshift} driver)
             (testing "A reads the table that a later run of B put in its place, as a run does"
               (make-table! driver database b "t1_new")
               (jdbc/with-db-transaction [conn (spec driver database (:database_details b))]
                 (jdbc/execute! conn [(str "DROP TABLE " (qualified driver b "t1"))])
                 (jdbc/execute! conn [(str "ALTER TABLE " (qualified driver b "t1_new") " RENAME TO \"t1\"")]))
               (is (= rows (select-rows driver a-spec b "t1")))))))))))

(defn- admin-query [driver database sql-params]
  (jdbc/query (sql-jdbc.conn/connection-details->spec driver (:details database)) sql-params))

(defn- login-user
  "The warehouse user of a workspace. H2 keeps it in the connection string."
  [driver w]
  (if (= :h2 driver)
    (second (re-find #"(?i);USER=([^;]+)" (-> w :database_details :db)))
    (-> w :database_details :user)))

(defn- user-exists? [driver database user]
  (boolean
   (seq (case driver
          :postgres  (admin-query driver database ["SELECT 1 FROM pg_catalog.pg_roles WHERE rolname = ?" user])
          :redshift  (admin-query driver database ["SELECT 1 FROM pg_user WHERE usename = ?" user])
          :clickhouse (admin-query driver database ["SELECT 1 FROM system.users WHERE name = ?" user])
          :h2        (admin-query driver database ["SELECT 1 FROM INFORMATION_SCHEMA.USERS WHERE USER_NAME = ?"
                                                   (u/upper-case-en user)])
          :sqlserver (admin-query driver database ["SELECT 1 FROM sys.database_principals WHERE name = ?" user])))))

(defn- namespace-exists? [driver database namespace]
  (boolean
   (seq (case driver
          (:postgres :redshift) (admin-query driver database ["SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?"
                                                              namespace])
          :clickhouse (admin-query driver database ["SELECT 1 FROM system.databases WHERE name = ?" namespace])
          :h2        (admin-query driver database ["SELECT 1 FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME = ?"
                                                   (u/upper-case-en namespace)])
          :sqlserver (admin-query driver database ["SELECT 1 FROM sys.schemas WHERE name = ?" namespace])))))

(defn- postgres-default-privileges-naming
  "The default privileges whose role or grantee is `user`."
  [database user]
  (admin-query :postgres database
               [(str "SELECT pg_catalog.pg_get_userbyid(d.defaclrole) AS for_role, "
                     "       pg_catalog.pg_get_userbyid(a.grantee) AS grantee "
                     "FROM pg_catalog.pg_default_acl d "
                     "CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) a "
                     "WHERE pg_catalog.pg_get_userbyid(d.defaclrole) = ? OR pg_catalog.pg_get_userbyid(a.grantee) = ?")
                user user]))

(defn- redshift-default-privileges-naming
  "The default privileges whose user or grantee is `user`. Redshift has no `aclexplode`."
  [database user]
  (filter (fn [{:keys [for_user acl]}]
            (or (= user for_user) (str/includes? (str "," acl) (str "," user "="))))
          (admin-query :redshift database
                       [(str "SELECT u.usename AS for_user, array_to_string(d.defaclacl, ',') AS acl "
                             "FROM pg_catalog.pg_default_acl d "
                             "JOIN pg_catalog.pg_user u ON u.usesysid = d.defacluser")])))

(deftest ^:synchronized teardown-in-either-order-after-the-grant-test
  (mt/test-drivers (drivers)
    (doseq [order [[:b :a] [:a :b]]]
      (testing (str "teardown order " order)
        (do-with-two-workspaces!
         (fn [database a b]
           (let [driver driver/*driver*
                 ws     {:a a :b b}]
             ;; both ways, as between a workspace and its base
             (driver/grant-workspace-read-access! driver database a [(:schema b)])
             (driver/grant-workspace-read-access! driver database b [(:schema a)])
             (make-table! driver database a "t1")
             (make-table! driver database b "t1")
             (doseq [[reader owner] [[a b] [b a]]]
               (is (= rows (select-rows driver (spec driver database (:database_details reader)) owner "t1"))))
             (doseq [k order]
               (testing (str "teardown of " k)
                 (is (nil? (try (driver/destroy-workspace-isolation! driver database (ws k))
                                nil
                                (catch Throwable t (ex-message t))))
                     "returns without an error")))
             (doseq [w [a b]
                     :let [user (login-user driver w)]]
               (is (not (user-exists? driver database user)) "the user is gone")
               (is (not (namespace-exists? driver database (:schema w))) "the namespace is gone")
               (when (= :postgres driver)
                 (is (empty? (postgres-default-privileges-naming database user))
                     "no default privilege names the user"))
               (when (= :redshift driver)
                 (is (empty? (redshift-default-privileges-naming database user))
                     "no default privilege names the user"))))))))))

(deftest ^:synchronized revoke-takes-back-the-default-privileges-of-the-grant-test
  (testing "on Postgres, a revoke removes the default privileges FOR ROLE the other workspace's user"
    (mt/test-driver :postgres
      (do-with-two-workspaces!
       (fn [database a b]
         (driver/grant-workspace-read-access! :postgres database a [(:schema b)])
         (is (some #(= (login-user :postgres b) (:for_role %))
                   (postgres-default-privileges-naming database (login-user :postgres a)))
             "premise: the grant made a default privilege for A FOR ROLE B's user")
         (driver/revoke-workspace-read-access! :postgres database a [(:schema b)])
         (is (empty? (postgres-default-privileges-naming database (login-user :postgres a)))))))))

(defn- workspace-row
  "The row of the workspace with `workspace-id` for the Database with `db-id`, with its output namespace as `:schema`."
  [workspace-id db-id]
  (let [row (t2/select-one :model/WorkspaceDatabase :workspace_id workspace-id :database_id db-id)]
    (assoc row :schema (:output_namespace row))))

(defn- do-with-workspaces-of-the-api!
  "Call `f` with the ids of two Databases, both on the test warehouse, and a function that creates a workspace on the
  given ones, building on a base if given, and returns its row for the first with its output namespace as `:schema`.
  Deletes what is left of the workspaces, the last one first."
  [f]
  (let [ids (atom ())]
    (mt/with-premium-features #{:workspaces}
      (mt/with-temp [:model/Database {db-1 :id} {:engine   driver/*driver*
                                                 :details  (:details (mt/db))
                                                 :settings {:database-enable-workspaces true}}
                     :model/Database {db-2 :id} {:engine   driver/*driver*
                                                 :details  (:details (mt/db))
                                                 :settings {:database-enable-workspaces true}}
                     :model/Table    _          {:db_id db-1 :schema "public" :active true}
                     :model/Table    _          {:db_id db-2 :schema "public" :active true}]
        (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
          (try
            (f db-1 db-2
               (fn [database-ids & [base]]
                 (let [{:keys [id]} (ws/create-workspace! {:name              (mt/random-name)
                                                           :creator_id        (mt/user->id :crowberto)
                                                           :database_ids      database-ids
                                                           :base_workspace_id (:workspace_id base)})]
                   (swap! ids conj id)
                   (workspace-row id (first database-ids)))))
            (finally
              (doseq [id @ids :when (ws/get-workspace id)]
                (ws/delete-workspace! id)))))))))

(deftest ^:synchronized base-and-workspace-read-each-other-test
  (mt/test-driver :postgres
    (do-with-workspaces-of-the-api!
     (fn [db-id other-db-id create!]
       (let [database (mt/db)
             login    #(spec :postgres database (:database_details %))
             reads?   (fn [reader owner table-name]
                        (= rows (select-rows :postgres (login reader) owner table-name)))
             base     (create! [db-id other-db-id])
             _        (make-table! :postgres database base "before")
             ws       (create! [db-id] base)
             sibling  (create! [db-id] base)]
         (sql-jdbc.execute/do-with-connection-with-options
          :postgres (login base) nil
          (fn [^java.sql.Connection open]
            (jdbc/query {:connection open} ["SELECT 1"])
            (make-table! :postgres database ws "t1")
            (testing "the base reads a table that the workspace makes later, also in a session that was open before"
              (is (reads? base ws "t1"))
              (is (= rows (select-rows :postgres {:connection open} ws "t1"))))))
         (testing "the workspace reads the tables of the base, made before and after its create"
           (make-table! :postgres database base "after")
           (is (reads? ws base "before"))
           (is (reads? ws base "after")))
         (testing "two workspaces on one base do not read each other"
           (is (thrown-with-msg? Exception #"permission denied" (reads? sibling ws "t1"))))
         (testing "a workspace cannot write in its base"
           (is (thrown-with-msg? Exception #"permission denied"
                                 (jdbc/execute! (login ws) [(str "DELETE FROM " (qualified :postgres base "before"))]))))
         (testing "the base loses the database and gets it again, with a new login and schema"
           (ws/remove-workspace-database! (:workspace_id base) db-id)
           (ws/add-workspace-database! (:workspace_id base) db-id)
           (let [new-base (workspace-row (:workspace_id base) db-id)]
             (is (not= (:schema base) (:schema new-base)) "premise")
             (make-table! :postgres database ws "t2")
             (make-table! :postgres database new-base "again")
             (testing "it reads the tables that the workspace has and makes"
               (is (reads? new-base ws "t1"))
               (is (reads? new-base ws "t2")))
             (testing "each workspace reads the new schema"
               (is (reads? ws new-base "again"))
               (is (reads? sibling new-base "again")))
             (testing "deleting them all leaves no user, namespace or default privilege"
               (run! #(ws/delete-workspace! (:workspace_id %)) [ws sibling new-base])
               (doseq [w    [base ws sibling new-base]
                       :let [user (login-user :postgres w)]]
                 (is (not (user-exists? :postgres database user)))
                 (is (not (namespace-exists? :postgres database (:schema w))))
                 (is (empty? (postgres-default-privileges-naming database user))))))))))))
