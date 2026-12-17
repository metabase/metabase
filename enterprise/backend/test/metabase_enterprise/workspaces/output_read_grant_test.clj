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

(defn- t1 [driver b]
  (sql.u/quote-name driver :table (:schema b) "t1"))

(defn- make-table!
  "As B's user, make table `t1` in B's output namespace with two rows."
  [driver database b]
  (let [b-spec (spec driver database (:database_details b))]
    (jdbc/execute! b-spec [(str "CREATE TABLE " (t1 driver b) " (id INT, v VARCHAR(8))")])
    (jdbc/execute! b-spec [(str "INSERT INTO " (t1 driver b) " VALUES (1, 'a'), (2, 'b')")])))

(defn- select-rows [driver spec b]
  (jdbc/query spec [(str "SELECT id, v FROM " (t1 driver b) " ORDER BY id")]))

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

(deftest ^:synchronized grant-covers-a-later-table-of-the-other-workspace-test
  (mt/test-drivers (drivers)
    (let [driver   driver/*driver*
          database (mt/db)
          a        (workspace driver database)
          b        (workspace driver database)]
      (try
        (init! driver database a)
        (init! driver database b)
        (mt/with-temp [:model/Database a-db {:engine driver :details (merge (:details database) (:database_details a))}]
          (sql-jdbc.execute/do-with-connection-with-options
           driver (driver.u/lib-database (:id a-db)) nil
           (fn [^java.sql.Connection conn]
             ;; this session of A is open before the grant
             (jdbc/query {:connection conn} ["SELECT 1"])
             (driver/grant-workspace-read-access! driver database a [(:schema b)])
             (make-table! driver database b)
             (testing "a new session of A reads the table that B's user made after the grant"
               (is (= [{:id 1 :v "a"} {:id 2 :v "b"}] (select-rows driver (spec driver database (:database_details a)) b))))
             (testing "a session of A that was open before the grant reads it too"
               (is (= [{:id 1 :v "a"} {:id 2 :v "b"}] (select-rows driver {:connection conn} b)))))))
        (when-not (= :mysql driver)
          ;; on MySQL a workspace is another database, and the listing reads only the Database's bound one
          (testing "the listing for A's login returns the table"
            (is (lists-t1? driver database a b))))
        (finally
          (destroy! driver database b)
          (destroy! driver database a))))))
