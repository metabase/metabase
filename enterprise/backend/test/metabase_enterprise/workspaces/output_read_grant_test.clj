(ns ^:mb/driver-tests metabase-enterprise.workspaces.output-read-grant-test
  "The login of one workspace (A) reads the output namespace of another workspace (B) on the same warehouse Database,
  through `driver/grant-workspace-read-access!`, including the tables that B's user makes after the grant, as a
  transform run of B would."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt]
   [metabase.util :as u]
   [metabase.util.log :as log]))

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
  "Init as provisioning does: the workspace, then its read grant on no input schema, which on MySQL grants the bound
  database that the user needs to connect at all. PostgreSQL init refuses a cluster where PUBLIC can create objects,
  which the shared test cluster allows."
  [driver database w]
  (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
    (driver/init-workspace-isolation! driver database w))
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
    (jdbc/execute! b-spec [(str "CREATE TABLE " (qualified driver b table-name) " (id INT, v VARCHAR(8))")])
    (jdbc/execute! b-spec [(str "INSERT INTO " (qualified driver b table-name) " VALUES (1, 'a'), (2, 'b')")])))

(defn- select-rows [driver spec b table-name]
  (jdbc/query spec [(str "SELECT id, v FROM " (qualified driver b table-name) " ORDER BY id")]))

(def ^:private rows [{:id 1 :v "a"} {:id 2 :v "b"}])

(defn- lists-t1?
  "Whether the driver's listing, which sync uses, returns B's `t1` for a Database that logs in as A. The listing leaves
  out every workspace isolation schema; here that exclusion is lifted, to see what the login itself may list."
  [driver database a b]
  (mt/with-dynamic-fn-redefs [driver.u/workspace-isolated-schema? (constantly false)]
    (mt/with-temp [:model/Database db {:engine driver :details (merge (:details database) (:database_details a))}]
      (contains? (into #{}
                       (map (fn [{:keys [schema name]}] [(u/lower-case-en (str schema)) (u/lower-case-en name)]))
                       (:tables (driver/describe-database driver (driver.u/lib-database (:id db)))))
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
         (when-not (= :mysql driver)
           ;; on MySQL a workspace is another database, and the listing reads only the Database's bound one
           (testing "the listing for A's login returns the table"
             (is (lists-t1? driver database a b)))))))))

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
             (is (= rows (select-rows driver a-spec b "t1"))))))))))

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
          :mysql     (admin-query driver database ["SELECT 1 FROM mysql.user WHERE User = ?" user])
          :h2        (admin-query driver database ["SELECT 1 FROM INFORMATION_SCHEMA.USERS WHERE USER_NAME = ?"
                                                   (u/upper-case-en user)])
          :sqlserver (admin-query driver database ["SELECT 1 FROM sys.database_principals WHERE name = ?" user])))))

(defn- namespace-exists? [driver database namespace]
  (boolean
   (seq (case driver
          :postgres  (admin-query driver database ["SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = ?" namespace])
          :mysql     (admin-query driver database ["SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?"
                                                   namespace])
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

(deftest ^:synchronized teardown-in-either-order-after-the-grant-test
  (mt/test-drivers (drivers)
    (doseq [order [[:b :a] [:a :b]]]
      (testing (str "teardown order " order)
        (do-with-two-workspaces!
         (fn [database a b]
           (let [driver driver/*driver*
                 ws     {:a a :b b}]
             (driver/grant-workspace-read-access! driver database a [(:schema b)])
             (make-table! driver database b "t1")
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
