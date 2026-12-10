(ns ^:mb/driver-tests metabase.driver.clickhouse-workspace-sync-test
  "What a real metadata sync of a ClickHouse Database that scans several databases lets a workspace created afterwards
  read: neither another workspace's output database nor the `system` database."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- denied?
  [spec sql]
  (try
    (jdbc/query spec [sql])
    false
    (catch java.sql.SQLException _
      true)))

(defn- create-workspace!
  "Creates a workspace on `db-id` through the endpoint. Returns `{:id :output :spec :input-schemas}`; `:spec` connects
  as the workspace user."
  [db-id]
  (let [ws-id (:id (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                         {:name (str "t1-sync-" (random-uuid)) :database_ids [db-id]}))
        wsd   (t2/select-one :model/WorkspaceDatabase :workspace_id ws-id :database_id db-id)]
    {:id            ws-id
     :output        (:output_namespace wsd)
     :input-schemas (set (:input_schemas wsd))
     :spec          (sql-jdbc.conn/connection-details->spec
                     :clickhouse (merge (:details (mt/db)) (:database_details wsd)))}))

(defn- delete-workspace! [ws-id]
  (try (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)) (catch Throwable _)))

(defn- do-with-input-database!
  "Creates the database `mb_in_<run>` with table `t` holding `(1, 'in')`, and a Database row on the test server with
  workspaces on and `details` merged into the test Database's details. Calls `f` with `:admin` (JDBC spec), `:input`
  (the database name) and `:db-id`. Drops what it created, and deletes every workspace that `f` puts in the atom
  `:workspaces`."
  [details f]
  (let [run-id     (subs (str (random-uuid)) 0 8)
        input      (str "mb_in_t1sync_" run-id)
        admin      (sql-jdbc.conn/connection-details->spec :clickhouse (:details (mt/db)))
        workspaces (atom [])]
    (try
      (jdbc/execute! admin [(format "CREATE DATABASE `%s`" input)])
      (jdbc/execute! admin [(format "CREATE TABLE `%s`.t (id Int32, v String) ENGINE = MergeTree ORDER BY id" input)])
      (jdbc/execute! admin [(format "INSERT INTO `%s`.t VALUES (1, 'in')" input)])
      (mt/with-temp [:model/Database {db-id :id} {:name     (str "t1-sync-" run-id)
                                                  :engine   :clickhouse
                                                  :details  (merge (:details (mt/db)) (details input))
                                                  :settings {:database-enable-workspaces true}}]
        (try
          (f {:admin admin :input input :db-id db-id :workspaces workspaces})
          (finally
            (doseq [ws-id (rseq @workspaces)]
              (delete-workspace! ws-id))
            (t2/delete! :model/Table :db_id db-id))))
      (finally
        (try (jdbc/execute! admin [(format "DROP DATABASE IF EXISTS `%s`" input)]) (catch Throwable _))))))

(deftest ^:synchronized sync-gives-no-workspace-another-workspace-output-database-test
  (mt/test-driver :clickhouse
    (mt/with-premium-features #{:workspaces}
      (do-with-input-database!
       (constantly {:enable-multiple-db true :db-filters-type "all" :db-filters-patterns ""})
       (fn [{:keys [admin input db-id workspaces]}]
         (t2/insert! :model/Table {:db_id db-id :schema input :name "t" :active true})
         (let [first-ws (create-workspace! db-id)
               own-t    (format "SELECT v FROM `%s`.own" (:output first-ws))]
           (swap! workspaces conj (:id first-ws))
           (jdbc/execute! (:spec first-ws) [(format "CREATE TABLE `%s`.own (id Int32, v String) ENGINE = MergeTree ORDER BY id"
                                                    (:output first-ws))])
           (jdbc/execute! (:spec first-ws) [(format "INSERT INTO `%s`.own VALUES (1, 'first-workspace-output')"
                                                    (:output first-ws))])
           (sync/sync-db-metadata! db-id)
           ;; the server holds other agents' databases; keep the rows of this test's two databases only
           (t2/update! :model/Table {:db_id db-id :schema [:not-in [input (:output first-ws)]]} {:active false})
           (let [second-ws (create-workspace! db-id)]
             (swap! workspaces conj (:id second-ws))
             (testing "premise: the first workspace user reads its own output table"
               (is (not (denied? (:spec first-ws) own-t))))
             (testing "control: the second workspace user reads the input database"
               (is (= [{:v "in"}] (jdbc/query (:spec second-ws) [(format "SELECT v FROM `%s`.t" input)]))))
             (testing "the second workspace user cannot read the first workspace's output database"
               (is (not (contains? (:input-schemas second-ws) (:output first-ws)))
                   (pr-str {:second-workspace-input-schemas (:input-schemas second-ws)
                            :active-table-rows (t2/select-fn-set (juxt :schema :name) :model/Table :db_id db-id :active true)}))
               (let [reads-own? (not (denied? (:spec second-ws) own-t))]
                 (is (not reads-own?))))
             (testing "control: the admin still reads the first workspace's output table"
               (is (not (denied? admin own-t)))))))))))

(deftest ^:synchronized sync-gives-no-workspace-the-system-database-test
  (mt/test-driver :clickhouse
    (mt/with-premium-features #{:workspaces}
      (do-with-input-database!
       (fn [input] {:enable-multiple-db true :db-filters-type "inclusion" :db-filters-patterns (str input ",system")})
       (fn [{:keys [admin input db-id workspaces]}]
         (sync/sync-db-metadata! db-id)
         (testing "premise: the sync wrote active Table rows for the input database and for `system`"
           (is (= #{input "system"}
                  (t2/select-fn-set :schema :model/Table :db_id db-id :active true))))
         (let [ws (create-workspace! db-id)]
           (swap! workspaces conj (:id ws))
           (testing "control: the workspace user reads the input database"
             (is (= [{:v "in"}] (jdbc/query (:spec ws) [(format "SELECT v FROM `%s`.t" input)]))))
           (testing "the workspace lists no `system` input schema, and its user holds no SELECT on `system`"
             (is (not (contains? (:input-schemas ws) "system")) (pr-str (:input-schemas ws)))
             (is (= []
                    (jdbc/query admin [(str "SELECT database, table FROM system.grants WHERE user_name = ? "
                                            "AND access_type = 'SELECT' AND database = 'system'")
                                       (-> (t2/select-one :model/WorkspaceDatabase :workspace_id (:id ws) :database_id db-id)
                                           :database_details :user)])))
             (let [reads-users? (not (denied? (:spec ws) "SELECT name FROM system.users"))]
               (is (not reads-users?))))))))))
