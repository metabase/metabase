(ns ^:mb/driver-tests metabase-enterprise.workspaces.worktree-workspace-e2e-test
  "The workspace of a remote sync worktree on the warehouse of each SQL driver with workspaces that these tests run on,
  on an instance that is not a workspace. Most tests provision the workspace with the workspace functions, as the
  instance that makes workspaces does, and hand its row to the worktree; a transform run of the worktree writes the
  copy of its target in the workspace, the worktree reads the copy with the workspace login, while the default
  worktree reads the real table. [[the-first-run-of-a-worktree-makes-its-workspace-test]] lets the first run of the
  worktree make the workspace, and the delete of the worktree tear it down in the warehouse."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.conversion :as qc]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase-enterprise.workspaces.transform-hooks :as ws.transform-hooks]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.postgres :as postgres]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql.util :as sql.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms.execute :as transforms.execute]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)
   (com.google.common.cache Cache)
   (metabase.sync.task.sync_databases SyncAndAnalyzeDatabase)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private drivers
  "The drivers of these tests: those with workspaces whose test warehouse lets a test make logins."
  #{:postgres :mysql})

(defn- names
  "The names of the warehouse objects of one test on `driver`: the table `:orders` and the table `:fresh`, which a run
  of the default worktree makes, in `:home`, the namespace of the test data; and `:table`, which quotes the name of a
  table of `:home`."
  [driver]
  (let [suffix (u/lower-case-en (mt/random-name))
        home   (copy.tu/test-data-schema)]
    {:home   home
     :orders (str "wtw_orders_" suffix)
     :fresh  (str "wtw_fresh_" suffix)
     ;; the quoted name of a table of `home`
     :table  #(sql.u/quote-name driver :table home %)}))

(def ^:private copy-query
  "The query of the transforms of these tests, which makes two rows with a column that the orders do not have."
  "SELECT 1 AS id, 1001 AS total, 7 AS extra UNION ALL SELECT 2, 1002, 7")

(defn- transform-row
  "A transform that writes the rows of [[copy-query]] to the table `table-name` of the namespace of the test data of
  the Database with `db-id`."
  [db-id home-schema table-name]
  {:name   (str "wtw-" table-name)
   :source {:type  :query
            :query (lib/native-query (lib-be/application-database-metadata-provider db-id) copy-query)}
   :target {:type :table, :schema home-schema, :name table-name}})

(defn- run-transform!
  "Run the transform with `transform-id` as this thread reads it, as a user does, and return the status of that run."
  [transform-id]
  (transforms.execute/execute! (t2/select-one :model/Transform :id transform-id) {:run-method :manual})
  (t2/select-one-fn :status :model/TransformRun :transform_id transform-id {:order-by [[:id :desc]]}))

(defn- read-table
  "What this thread reads of the Table with `table-id` of the Database with `db-id`: its column names and its rows."
  [db-id table-id]
  (let [mp     (lib-be/application-database-metadata-provider db-id)
        result (qp/process-query (lib/query mp (lib.metadata/table mp table-id)))]
    {:columns (set (map (comp u/lower-case-en :name) (get-in result [:data :cols])))
     :rows    (count (get-in result [:data :rows]))}))

(defn- current-login
  "The login that this thread's connections to the Database with `db-id` use, as the warehouse names it, without a
  host."
  [db-id]
  (let [sql (if (= :mysql driver/*driver*) "SELECT CURRENT_USER() AS u" "SELECT current_user AS u")]
    (-> (qp/process-query {:database db-id :type :native :native {:query sql}})
        (get-in [:data :rows 0 0])
        (str/split #"@")
        first)))

(defn- namespace-exists?
  "Whether the warehouse at `spec` has the schema, or on MySQL the database, `namespace-name`."
  [spec namespace-name]
  (seq (jdbc/query spec ["SELECT schema_name FROM information_schema.schemata WHERE schema_name = ?" namespace-name])))

(defn- worktree-pool-keys
  "The keys of the open connection pools of this process for the workspace login of the worktree with `worktree-id`."
  [worktree-id]
  (filter #(= worktree-id (nth % 2)) (keys (.asMap ^Cache (#'sql-jdbc.conn/swapped-connection-pools)))))

(defn- hand-workspace!
  "Provision a workspace for the Database with `db-id`, as the instance that makes workspaces does, and hand it to the
  remote sync worktree with `worktree-id`. Returns the id of the Workspace."
  [worktree-id db-id]
  (let [{ws-id :id} (ws/create-workspace! {:name         (str "Worktree " worktree-id)
                                           :creator_id   (mt/user->id :crowberto)
                                           :database_ids [db-id]})]
    (t2/update! :model/Workspace :id ws-id {:worktree_id worktree-id})
    ws-id))

(defn- tear-down-workspace!
  "Tear down the workspace of the remote sync worktree with `worktree-id` in the warehouse, as the instance that made it
  does, and close the worktree's connection pools of this process."
  [worktree-id]
  (try
    (when-let [ws-id (t2/select-one-pk :model/Workspace :worktree_id worktree-id)]
      (ws/delete-workspace! ws-id))
    (finally
      (sql-jdbc.conn/invalidate-worktree-pools! worktree-id))))

(deftest ^:synchronized a-worktree-runs-transforms-through-its-workspace-test
  (mt/test-drivers drivers
    (let [{:keys [home orders fresh table]} (names driver/*driver*)
          home-schema                       (when-not (= :mysql driver/*driver*) home)
          spec                              (sql-jdbc.conn/connection-details->spec driver/*driver* (:details (mt/db)))]
      (mt/with-premium-features #{:workspaces :transforms-basic}
        ;; the provisioning checks that `public` lets no login create objects, which the shared test warehouses allow
        (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
          (mt/test-helpers-set-global-values!
            (copy.tu/do-with-driver-warehouse!
             [(str "CREATE TABLE " (table orders) " (id INT PRIMARY KEY, total INT, gone VARCHAR(20))")
              (str "INSERT INTO " (table orders) " VALUES "
                   (str/join ", " (for [i (range 1 11)] (format "(%d, %d, 'g')" i i))))]
             [(str "DROP TABLE " (table orders))
              (str "DROP TABLE " (table fresh))]
             (fn [{db-id :id} run-statements!]
               (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces true}})
               (sync/sync-database! db-id {:scan :schema})
               (mt/with-temp [:model/RemoteSyncWorktree {wt :id}       {:branch (mt/random-name)}
                              :model/Database           {off-id :id}   {:engine  driver/*driver*
                                                                        :details (:details (mt/db))}
                              :model/Transform          {fresh-xf :id} (transform-row db-id home-schema fresh)]
                 (try
                   (let [;; transforms of the worktree, which the delete of the worktree deletes
                         [xf off-xf] (ws.tu/in-worktree wt #(mapv (partial t2/insert-returning-pk! :model/Transform)
                                                                  [(transform-row db-id home-schema orders)
                                                                   (transform-row off-id home-schema orders)]))
                         orders-id (t2/select-one-pk :model/Table :db_id db-id :name orders)
                         real      {:columns #{"id" "total" "gone"} :rows 10}
                         copy      {:columns #{"id" "total" "extra"} :rows 2}]
                     (hand-workspace! wt db-id)
                     (testing "a run of the worktree writes the copy in its workspace"
                       (is (= :succeeded (ws.tu/in-worktree wt #(run-transform! xf)))))
                     (let [{ws-id :id}                      (t2/select-one :model/Workspace :worktree_id wt)
                           {ws-user :user} (:database_details (t2/select-one :model/WorkspaceDatabase
                                                                             :workspace_id ws-id))]
                       (testing "the worktree reads the copy, and the default worktree the real table"
                         (is (= copy (ws.tu/in-worktree wt #(read-table db-id orders-id))))
                         (is (= real (read-table db-id orders-id))))
                       (testing "the worktree's queries use the workspace login"
                         (is (= ws-user (ws.tu/in-worktree wt #(current-login db-id))))
                         (is (not= ws-user (current-login db-id))))
                       (testing "a write connection outside a run stays refused"
                         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                                               (ws.tu/in-worktree wt #(driver.conn/with-write-connection
                                                                        (sql-jdbc.conn/db->pooled-connection-spec db-id))))))
                       (testing "a second run reuses the workspace"
                         (when (= :mysql driver/*driver*)
                           ;; a run on MySQL does not find the table it wrote in the database of a workspace
                           (let [{:keys [db schema name]} (ws.tu/in-worktree wt #(ws.transform-hooks/workspace-transform-target
                                                                                  db-id
                                                                                  {:type :table :schema home-schema :name orders}))]
                             (run-statements! [(str "DROP TABLE "
                                                    (apply sql.u/quote-name :mysql :table (remove nil? [db schema name])))])))
                         (is (= :succeeded (ws.tu/in-worktree wt #(run-transform! xf))))
                         (is (= [ws-id] (t2/select-pks-vec :model/Workspace :worktree_id wt)))
                         (is (= 1 (t2/count :model/WorkspaceDatabase :workspace_id ws-id)))
                         (is (= copy (ws.tu/in-worktree wt #(read-table db-id orders-id)))))
                       (testing "a run on a Database that the worktree has no workspace for does not succeed"
                         (is (not= :succeeded (try (ws.tu/in-worktree wt #(run-transform! off-xf))
                                                   (catch ExceptionInfo _ :refused))))
                         (is (= 1 (t2/count :model/WorkspaceDatabase :workspace_id ws-id))))
                       (testing "the default worktree runs transforms as before, without a workspace"
                         (let [worktree-workspaces (t2/select-pks-set :model/Workspace :worktree_id [:not= nil])]
                           (is (= :succeeded (run-transform! fresh-xf)))
                           (is (= 2 (count (jdbc/query spec [(str "SELECT id FROM " (table fresh))]))))
                           (is (= worktree-workspaces (t2/select-pks-set :model/Workspace :worktree_id [:not= nil])))))
                       (testing "the worktree's connections have pools of their own"
                         (is (seq (worktree-pool-keys wt))))))
                   (finally
                     (u/ignore-exceptions (tear-down-workspace! wt))
                     (when (t2/exists? :model/RemoteSyncWorktree :id wt)
                       (u/ignore-exceptions (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))))))))))))

(deftest ^:synchronized a-login-in-the-additional-options-does-not-replace-the-workspace-login-test
  (mt/test-driver :postgres
    (let [{:keys [home orders table]} (names :postgres)
          ;; the Database's own login, also in the options of its JDBC URL
          login-options               (fn [{:keys [user password]}] (str "user=" user "&password=" password))]
      (mt/with-premium-features #{:workspaces :transforms-basic}
        (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
          (mt/test-helpers-set-global-values!
            (copy.tu/do-with-driver-warehouse!
             [(str "CREATE TABLE " (table orders) " (id INT PRIMARY KEY, login TEXT)")]
             [(str "DROP TABLE " (table orders))]
             (fn [{db-id :id :keys [details]} _run-statements!]
               (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces true}})
               (sync/sync-database! db-id {:scan :schema})
               (mt/with-temp [:model/RemoteSyncWorktree {wt :id} {:branch (mt/random-name)}]
                 (try
                   (let [xf (ws.tu/in-worktree wt
                                               #(t2/insert-returning-pk!
                                                 :model/Transform
                                                 (assoc-in (transform-row db-id home orders)
                                                           [:source :query]
                                                           (lib/native-query
                                                            (lib-be/application-database-metadata-provider db-id)
                                                            "SELECT 1 AS id, current_user::text AS login"))))]
                     (hand-workspace! wt db-id)
                     (testing "control: without the options, the worktree reads with the workspace login"
                       (is (= :succeeded (ws.tu/in-worktree wt #(run-transform! xf))))
                       (let [{ws-login :user} (:database_details (t2/select-one :model/WorkspaceDatabase
                                                                                :database_id db-id
                                                                                :status :provisioned))]
                         ;; compares the logins without showing them
                         (is (true? (= ws-login (ws.tu/in-worktree wt #(current-login db-id)))))))
                     (t2/update! :model/Database :id db-id {:details (assoc details :additional-options
                                                                            (login-options details))})
                     (sql-jdbc.conn/invalidate-pool-for-db! db-id)
                     (sql-jdbc.conn/invalidate-worktree-pools! wt)
                     (testing "with the options, no connection of the worktree uses the Database's own login"
                       (is (thrown-with-msg? ExceptionInfo #"sets user in its additional JDBC connection options"
                                             (ws.tu/in-worktree wt #(current-login db-id))))
                       (is (not= :succeeded (try (ws.tu/in-worktree wt #(run-transform! xf))
                                                 (catch ExceptionInfo _ :refused))))))
                   (finally
                     (u/ignore-exceptions (tear-down-workspace! wt))
                     (when (t2/exists? :model/RemoteSyncWorktree :id wt)
                       (u/ignore-exceptions (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))))))))))))

;; a deftype, as in `metabase.sync.task.sync-databases-test`: a defrecord emits a `put` that clashes with the interface
(deftype ^:private JobContext [job-data-map]
  org.quartz.JobExecutionContext
  (getMergedJobDataMap [_this] (org.quartz.JobDataMap. job-data-map))

  qc/JobDataMapConversion
  (from-job-data [this]
    (.getMergedJobDataMap this)))

(defn- run-sync-job!
  "Fire the Database sync job for the Database with `db-id` as Quartz does: `execute` on a new instance."
  [db-id]
  (.execute (SyncAndAnalyzeDatabase.) (JobContext. {"db-id" db-id})))

(deftest ^:synchronized the-copies-of-a-worktree-stay-current-test
  (mt/test-drivers drivers
    (let [{:keys [home orders table]} (names driver/*driver*)
          home-schema                 (when-not (= :mysql driver/*driver*) home)
          stray                       (str orders "_stray")]
      (mt/with-premium-features #{:workspaces :transforms-basic :remote-sync}
        (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
          (mt/test-helpers-set-global-values!
            (copy.tu/do-with-driver-warehouse!
             [(str "CREATE TABLE " (table orders) " (id INT PRIMARY KEY, total INT, gone VARCHAR(20))")
              (str "INSERT INTO " (table orders) " VALUES (1, 1, 'g')")]
             [(str "DROP TABLE " (table orders))]
             (fn [{db-id :id} run-statements!]
               (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces true}})
               (sync/sync-database! db-id {:scan :schema})
               (mt/with-temp [:model/RemoteSyncWorktree {wt :id} {:branch (mt/random-name)}]
                 (try
                   (let [xf        (ws.tu/in-worktree wt #(t2/insert-returning-pk! :model/Transform
                                                                                   (transform-row db-id home-schema orders)))
                         orders-id (t2/select-one-pk :model/Table :db_id db-id :name orders)
                         _         (hand-workspace! wt db-id)
                         _         (is (= :succeeded (ws.tu/in-worktree wt #(run-transform! xf))))
                         place     (ws.tu/in-worktree wt #(ws.transform-hooks/workspace-transform-target
                                                           db-id {:type :table :schema home-schema :name orders}))
                         quoted    (fn [table-name]
                                     (apply sql.u/quote-name driver/*driver* :table
                                            (remove nil? [(:db place) (:schema place) table-name])))
                         columns   #(:columns (ws.tu/in-worktree wt (fn [] (read-table db-id orders-id))))]
                     (is (= #{"id" "total" "extra"} (columns)))
                     (testing "a column added to the copy outside a run is read in the worktree after the job"
                       (run-statements! [(str "ALTER TABLE " (quoted (:name place)) " ADD COLUMN added INT")])
                       (run-sync-job! db-id)
                       (is (= #{"id" "total" "extra" "added"} (columns)))
                       (testing "and the default worktree reads the real table"
                         (is (= #{"id" "total" "gone"} (:columns (read-table db-id orders-id))))))
                     (testing "the manual sync route of the worktree describes its copies, and runs no main sync"
                       (run-statements! [(str "ALTER TABLE " (quoted (:name place)) " ADD COLUMN by_route INT")])
                       (let [main-syncs (atom 0)]
                         (mt/with-dynamic-fn-redefs [quick-task/submit-task!      (fn [f] (f) nil)
                                                     sync/schedule-database-sync! (fn [_] (swap! main-syncs inc))]
                           (mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" db-id)
                                                 {:request-options {:headers {"x-metabase-worktree-id" (str wt)}}}))
                         (is (= 0 @main-syncs))
                         (is (= #{"id" "total" "extra" "added" "by_route"} (columns)))))
                     (testing "a table of the workspace namespace that no transform made is not shown"
                       (run-statements! [(str "CREATE TABLE " (quoted stray) " (id INT)")])
                       (run-sync-job! db-id)
                       (is (= 0 (mdb/with-all-worktrees-scope
                                  (t2/count (t2/table-name :model/Table) :db_id db-id :name stray)))))
                     (testing "a copy dropped outside a run is no longer listed in the worktree"
                       (run-statements! [(str "DROP TABLE " (quoted (:name place)))])
                       (run-sync-job! db-id)
                       (is (false? (ws.tu/in-worktree wt #(t2/select-one-fn :active :model/Table :id orders-id))))
                       (is (true? (t2/select-one-fn :active :model/Table :id orders-id)))))
                   (finally
                     (u/ignore-exceptions (tear-down-workspace! wt))
                     (when (t2/exists? :model/RemoteSyncWorktree :id wt)
                       (u/ignore-exceptions (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))))))))))))

(deftest ^:synchronized the-first-run-of-a-worktree-makes-its-workspace-test
  (mt/test-drivers drivers
    (let [{:keys [home orders fresh table]} (names driver/*driver*)
          home-schema                       (when-not (= :mysql driver/*driver*) home)
          spec                              (sql-jdbc.conn/connection-details->spec driver/*driver* (:details (mt/db)))]
      (mt/with-premium-features #{:workspaces :transforms-basic}
        ;; the provisioning checks that `public` lets no login create objects, which the shared test warehouses allow
        (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
          (mt/test-helpers-set-global-values!
            (copy.tu/do-with-driver-warehouse!
             [(str "CREATE TABLE " (table orders) " (id INT PRIMARY KEY, total INT, gone VARCHAR(20))")
              (str "INSERT INTO " (table orders) " VALUES "
                   (str/join ", " (for [i (range 1 11)] (format "(%d, %d, 'g')" i i))))]
             [(str "DROP TABLE " (table orders))
              (str "DROP TABLE " (table fresh))]
             (fn [{db-id :id} run-statements!]
               (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces true}})
               (sync/sync-database! db-id {:scan :schema})
               (mt/with-temp [:model/RemoteSyncWorktree {wt :id}       {:branch (mt/random-name)}
                              :model/Database           {off-id :id}   {:engine  driver/*driver*
                                                                        :details (:details (mt/db))}
                              :model/Transform          {fresh-xf :id} (transform-row db-id home-schema fresh)]
                 (try
                   (let [;; transforms of the worktree, which the delete of the worktree deletes
                         [xf off-xf] (ws.tu/in-worktree wt #(mapv (partial t2/insert-returning-pk! :model/Transform)
                                                                  [(transform-row db-id home-schema orders)
                                                                   (transform-row off-id home-schema orders)]))
                         orders-id (t2/select-one-pk :model/Table :db_id db-id :name orders)
                         real      {:columns #{"id" "total" "gone"} :rows 10}
                         copy      {:columns #{"id" "total" "extra"} :rows 2}]
                     (testing "the first run of the worktree makes its workspace and the copy"
                       (is (= :succeeded (ws.tu/in-worktree wt #(run-transform! xf))))
                       (is (= 1 (t2/count :model/Workspace :worktree_id wt))))
                     (let [{ws-id :id}                      (t2/select-one :model/Workspace :worktree_id wt)
                           {ws-ns :output_namespace
                            {ws-user :user} :database_details} (t2/select-one :model/WorkspaceDatabase
                                                                              :workspace_id ws-id)]
                       (testing "the worktree reads the copy, and the default worktree the real table"
                         (is (= copy (ws.tu/in-worktree wt #(read-table db-id orders-id))))
                         (is (= real (read-table db-id orders-id))))
                       (testing "the worktree's queries use the workspace login"
                         (is (= ws-user (ws.tu/in-worktree wt #(current-login db-id))))
                         (is (not= ws-user (current-login db-id))))
                       (testing "a write connection outside a run stays refused"
                         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                                               (ws.tu/in-worktree wt #(driver.conn/with-write-connection
                                                                        (sql-jdbc.conn/db->pooled-connection-spec db-id))))))
                       (testing "a second run reuses the workspace"
                         (when (= :mysql driver/*driver*)
                           ;; a run on MySQL does not find the table it wrote in the database of a workspace
                           (let [{:keys [db schema name]} (ws.tu/in-worktree wt #(ws.transform-hooks/workspace-transform-target
                                                                                  db-id
                                                                                  {:type :table :schema home-schema :name orders}))]
                             (run-statements! [(str "DROP TABLE "
                                                    (apply sql.u/quote-name :mysql :table (remove nil? [db schema name])))])))
                         (is (= :succeeded (ws.tu/in-worktree wt #(run-transform! xf))))
                         (is (= [ws-id] (t2/select-pks-vec :model/Workspace :worktree_id wt)))
                         (is (= 1 (t2/count :model/WorkspaceDatabase :workspace_id ws-id)))
                         (is (= copy (ws.tu/in-worktree wt #(read-table db-id orders-id)))))
                       (testing "a run on a Database without workspaces is refused, and makes nothing"
                         (is (thrown-with-msg? ExceptionInfo #"doesn't allow workspaces"
                                               (ws.tu/in-worktree wt #(run-transform! off-xf))))
                         (is (= 1 (t2/count :model/WorkspaceDatabase :workspace_id ws-id))))
                       (testing "the default worktree runs transforms as before, without a workspace"
                         (let [worktree-workspaces (t2/select-pks-set :model/Workspace :worktree_id [:not= nil])]
                           (is (= :succeeded (run-transform! fresh-xf)))
                           (is (= 2 (count (jdbc/query spec [(str "SELECT id FROM " (table fresh))]))))
                           (is (= worktree-workspaces (t2/select-pks-set :model/Workspace :worktree_id [:not= nil])))))
                       (testing "the delete of the worktree tears its workspace down"
                         (is (namespace-exists? spec ws-ns))
                         (is (seq (worktree-pool-keys wt)))
                         (remote-sync-worktree/delete-remote-sync-worktrees! [wt])
                         (is (not (namespace-exists? spec ws-ns)))
                         (is (= 0 (t2/count :model/Workspace :id ws-id)))
                         (is (empty? (worktree-pool-keys wt))))))
                   (finally
                     (when (t2/exists? :model/RemoteSyncWorktree :id wt)
                       (u/ignore-exceptions (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))))))))))))

(deftest ^:synchronized a-first-run-refuses-a-login-in-the-additional-options-test
  (mt/test-driver :postgres
    (let [{:keys [home orders table]} (names :postgres)]
      (mt/with-premium-features #{:workspaces :transforms-basic}
        (mt/with-dynamic-fn-redefs [postgres/check-no-public-create-anywhere! (constantly nil)]
          (mt/test-helpers-set-global-values!
            (copy.tu/do-with-driver-warehouse!
             [(str "CREATE TABLE " (table orders) " (id INT PRIMARY KEY, total INT)")]
             [(str "DROP TABLE " (table orders))]
             (fn [{db-id :id {:keys [user password] :as details} :details} _run-statements!]
               (t2/update! :model/Database :id db-id {:settings {:database-enable-workspaces true}
                                                      ;; the Database's own login, also in the options of its JDBC URL
                                                      :details  (assoc details :additional-options
                                                                       (str "user=" user "&password=" password))})
               (sql-jdbc.conn/invalidate-pool-for-db! db-id)
               (mt/with-temp [:model/RemoteSyncWorktree {wt :id} {:branch (mt/random-name)}]
                 (try
                   (let [xf (ws.tu/in-worktree wt #(t2/insert-returning-pk! :model/Transform
                                                                            (transform-row db-id home orders)))]
                     (is (thrown-with-msg? ExceptionInfo #"sets user in its additional JDBC connection options"
                                           (ws.tu/in-worktree wt #(run-transform! xf))))
                     (is (= 0 (t2/count :model/Workspace :worktree_id wt))))
                   (finally
                     (when (t2/exists? :model/RemoteSyncWorktree :id wt)
                       (u/ignore-exceptions (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))))))))))))
