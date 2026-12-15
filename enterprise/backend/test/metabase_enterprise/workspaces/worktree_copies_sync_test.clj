(ns metabase-enterprise.workspaces.worktree-copies-sync-test
  "The copies of a worktree with a workspace stay current when the warehouse changes outside a transform run: the
  Database sync job and the manual sync routes describe them, in the worktree's scope, through one sync unit. An H2
  warehouse, and a workspace whose login is the Database's own.
  [[metabase-enterprise.workspaces.worktree-workspace-e2e-test]] runs the same on real warehouses."
  (:require
   [clojure.test :refer :all]
   [clojurewerkz.quartzite.conversion :as qc]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.sync.core :as sync]
   [metabase.sync.task.sync-databases :as task.sync-databases]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.quick-task :as quick-task]
   [toucan2.core :as t2])
  (:import
   (metabase.sync.task.sync_databases SyncAndAnalyzeDatabase)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces :remote-sync}
      (thunk))))

;; a deftype, as in `metabase.sync.task.sync-databases-test`: a defrecord emits a `put` that clashes with the interface
(deftype ^:private JobContext [job-data-map]
  org.quartz.JobExecutionContext
  (getMergedJobDataMap [_this] (org.quartz.JobDataMap. job-data-map))

  qc/JobDataMapConversion
  (from-job-data [this]
    (.getMergedJobDataMap this)))

(defn- run-job!
  "Fire the Database sync job for the Database with `database-id` as Quartz does: `execute` on a new instance."
  [database-id]
  (.execute (SyncAndAnalyzeDatabase.) (JobContext. {"db-id" database-id})))

(def ^:private warehouse
  "A production table, and its copy in the namespace of a workspace, with a column of its own."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
   "CREATE SCHEMA \"mb__isolation_ws\""
   "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, TOTAL INT, EXTRA INT)"])

(defn- order-columns
  "The active columns of ORDERS of `database` as this thread reads them, or nil when it lists no ORDERS."
  [database]
  (when-let [table-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS" :active true)]
    (t2/select-fn-set :name :model/Field :table_id table-id :active true)))

(defn- do-with-worktree-copy!
  "Call `f` with a synced Database of the H2 warehouse of `statements` plus [[warehouse]], the id of a side worktree
  with a workspace for it, whose run synced the copy of ORDERS, and the id of a side worktree without a workspace."
  [statements f]
  (mt/with-temp [:model/RemoteSyncWorktree {wt :id}    {:branch (mt/random-name)}
                 :model/RemoteSyncWorktree {plain :id} {:branch (mt/random-name)}]
    (copy.tu/do-with-warehouse!
     (concat warehouse statements)
     (fn [database]
       (mt/with-temp [:model/Workspace         {ws-id :id} {:name        "w"
                                                            :creator_id  (mt/user->id :crowberto)
                                                            :worktree_id wt}
                      :model/WorkspaceDatabase _           {:workspace_id     ws-id
                                                            :database_id      (:id database)
                                                            :database_details {}
                                                            :output_namespace "mb__isolation_ws"
                                                            :input_schemas    ["PUBLIC"]
                                                            :status           :provisioned}]
         (try
           (sync/sync-database! (:id database))
           (ws.tu/in-worktree wt #(do (copy.tu/remap! database "ORDERS")
                                      (copy.tu/sync-copy! database "ORDERS")))
           (f database wt plain)
           (finally
             (sql-jdbc.conn/invalidate-worktree-pools! wt))))))))

(deftest the-job-describes-a-column-added-to-a-copy-outside-a-run-test
  (do-with-worktree-copy!
   []
   (fn [database wt _plain]
     (is (= #{"ID" "TOTAL" "EXTRA"} (ws.tu/in-worktree wt #(order-columns database))))
     (copy.tu/exec! (:details database) "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN ADDED INT")
     (run-job! (:id database))
     (testing "the worktree reads the new column of its copy"
       (is (= #{"ID" "TOTAL" "EXTRA" "ADDED"} (ws.tu/in-worktree wt #(order-columns database)))))
     (testing "the default worktree reads the warehouse table, as before"
       (is (= #{"ID" "TOTAL"} (order-columns database)))))))

(deftest the-job-deactivates-a-dropped-copy-test
  (do-with-worktree-copy!
   []
   (fn [database wt _plain]
     (copy.tu/exec! (:details database) "DROP TABLE \"mb__isolation_ws\".PUBLIC__ORDERS")
     (run-job! (:id database))
     (testing "the worktree no longer lists the table whose copy is gone"
       (is (nil? (ws.tu/in-worktree wt #(order-columns database)))))
     (testing "the default worktree still lists it"
       (is (= #{"ID" "TOTAL"} (order-columns database))))
     (testing "a copy that a later change makes again is listed again"
       (copy.tu/exec! (:details database) "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, AGAIN INT)")
       (run-job! (:id database))
       (is (= #{"ID" "AGAIN"} (ws.tu/in-worktree wt #(order-columns database))))))))

(deftest a-table-that-no-transform-made-is-not-shown-test
  (do-with-worktree-copy!
   ["CREATE TABLE \"mb__isolation_ws\".STRAY (ID INT)"
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__STRAY (ID INT)"]
   (fn [database _wt _plain]
     (run-job! (:id database))
     (testing "no worktree has a row for a table of the workspace namespace that no remapping points to"
       (is (= #{"ORDERS"}
              (mdb/with-all-worktrees-scope
                (t2/select-fn-set :name (t2/table-name :model/Table) :db_id (:id database)))))))))

(deftest the-job-refreshes-the-list-values-of-a-copy-test
  (do-with-worktree-copy!
   ["ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN SEG VARCHAR(10)"
    "INSERT INTO \"mb__isolation_ws\".PUBLIC__ORDERS (ID, TOTAL, EXTRA, SEG) VALUES (1, 1, 1, 'first')"]
   (fn [database wt _plain]
     (let [seg-id (ws.tu/in-worktree wt #(t2/select-one-pk :model/Field
                                                           :table_id (t2/select-one-pk :model/Table
                                                                                       :db_id (:id database) :name "ORDERS")
                                                           :name "SEG"))]
       (is (= ["first"] (ws.tu/in-worktree wt #(copy.tu/list-values! seg-id))))
       (copy.tu/exec! (:details database) "UPDATE \"mb__isolation_ws\".PUBLIC__ORDERS SET SEG = 'second'")
       (run-job! (:id database))
       (testing "the worktree lists the values that its copy has now"
         (is (= ["second"] (ws.tu/in-worktree wt #(copy.tu/list-values! seg-id)))))))))

(defn- warehouse-calls!
  "Call `thunk`, and return the number of connections it opened to a warehouse and of connection tests it made."
  [thunk]
  (let [calls        (atom 0)
        with-conn    (get-method sql-jdbc.execute/do-with-connection-with-options :sql-jdbc)
        can-connect? driver/can-connect?]
    (with-redefs [driver/can-connect?                              (fn [& args]
                                                                     (swap! calls inc)
                                                                     (apply can-connect? args))
                  sql-jdbc.execute/do-with-connection-with-options (fn [driver db options f]
                                                                     (swap! calls inc)
                                                                     (with-conn driver db options f))]
      (thunk))
    @calls))

(deftest the-job-in-a-worktree-without-a-workspace-test
  (do-with-worktree-copy!
   []
   (fn [database _wt plain]
     ;; as Quartz runs it, with no user
     (let [job! #(mdb/with-worktree-scope plain
                   (#'task.sync-databases/sync-and-analyze-database! (JobContext. {"db-id" (:id database)})))]
       (testing "its body sends no warehouse statement"
         (is (= 0 (warehouse-calls! job!))))
       (testing "and runs at most one app DB statement"
         (is (>= 1 (copy.tu/statement-count job!))))))))

(deftest the-job-syncs-the-default-worktree-as-before-test
  (testing "on an instance with no side worktree and no workspace, the job's sync of a Database sends the warehouse
            what the main sync sends, and runs the app DB statements of the main sync and two more: the check that the
            Database is no stub, as before, and the list of worktrees that every job of each worktree reads"
    (copy.tu/do-with-warehouse!
     ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"]
     (fn [database]
       (sync/sync-database! (:id database))
       (let [main-sync! #(mdb/with-default-worktree-scope
                           (#'task.sync-databases/sync-and-analyze-database*! (:id database)))
             job!       #(run-job! (:id database))]
         (testing "premise: the default worktree is the only one"
           (is (= [true] (t2/select-fn-vec :is_default :model/RemoteSyncWorktree))))
         (is (= (warehouse-calls! main-sync!) (warehouse-calls! job!)))
         (is (= (+ 2 (copy.tu/statement-count main-sync!)) (copy.tu/statement-count job!))))))))

(defn- with-synchronous-quick-tasks!
  "Call `thunk` with quick tasks run on the submitting thread, before the submit returns."
  [thunk]
  (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [f] (f) nil)]
    (thunk)))

(deftest the-manual-sync-route-describes-the-worktree-copies-test
  (do-with-worktree-copy!
   []
   (fn [database wt plain]
     (copy.tu/exec! (:details database)
                    "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN ADDED INT"
                    "ALTER TABLE PUBLIC.ORDERS ADD COLUMN MAIN_ONLY INT")
     (let [main-syncs (atom 0)
           post!      (fn [worktree-id url]
                        (mt/user-http-request :crowberto :post 200 url
                                              {:request-options {:headers {"x-metabase-worktree-id"
                                                                           (str worktree-id)}}}))]
       (mt/with-dynamic-fn-redefs [sync/schedule-database-sync! (fn [_] (swap! main-syncs inc))]
         (with-synchronous-quick-tasks!
           (fn []
             (testing "the Database route, in a side worktree with a workspace, describes the worktree's copies"
               (is (= {:status "ok"} (post! wt (format "database/%d/sync_schema" (:id database)))))
               (is (= #{"ID" "TOTAL" "EXTRA" "ADDED"} (ws.tu/in-worktree wt #(order-columns database))))
               (testing "and runs no main sync"
                 (is (= 0 @main-syncs))
                 (is (= #{"ID" "TOTAL"} (order-columns database)))))
             (testing "in a side worktree without a workspace, it runs the main sync, as before"
               (post! plain (format "database/%d/sync_schema" (:id database)))
               (is (= 1 @main-syncs)))
             (testing "in the default worktree, it runs the main sync, as before"
               (post! mdb/default-worktree-id (format "database/%d/sync_schema" (:id database)))
               (is (= 2 @main-syncs))))))
       (testing "the Table route, in a side worktree with a workspace, describes the copy of that table only"
         (copy.tu/exec! (:details database)
                        "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN BY_TABLE INT")
         (let [table-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")]
           (with-synchronous-quick-tasks! #(post! wt (format "table/%d/sync_schema" table-id)))
           (is (= #{"ID" "TOTAL" "EXTRA" "ADDED" "BY_TABLE"} (ws.tu/in-worktree wt #(order-columns database))))
           (is (= #{"ID" "TOTAL"} (order-columns database)))))))))

(deftest the-manual-sync-routes-describe-the-copies-of-the-default-worktree-of-a-workspace-instance-test
  (testing "on a workspace instance, the routes in the default worktree sync the warehouse and then describe the
            worktree's copies, as the job does"
    (copy.tu/do-with-warehouse!
     warehouse
     (fn [database]
       (sync/sync-database! (:id database))
       (t2/update! :model/Database :id (:id database) {:settings {:database-workspace-schema "mb__isolation_ws"}})
       (ws.tu/with-workspace-mode
         (ws.tu/in-worktree mdb/default-worktree-id #(do (copy.tu/remap! database "ORDERS")
                                                         (copy.tu/sync-copy! database "ORDERS")))
         (testing "premise: the default worktree reads its copy"
           (is (= #{"ID" "TOTAL" "EXTRA"} (order-columns database))))
         (copy.tu/exec! (:details database)
                        "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN ADDED INT"
                        "ALTER TABLE PUBLIC.ORDERS ADD COLUMN MAIN_ONLY INT")
         (with-synchronous-quick-tasks!
           #(mt/user-http-request :crowberto :post 200 (format "database/%d/sync_schema" (:id database))))
         (testing "the Database route describes the copy"
           (is (= #{"ID" "TOTAL" "EXTRA" "ADDED"} (order-columns database))))
         (testing "and syncs the warehouse"
           (is (= #{"ID" "TOTAL" "MAIN_ONLY"} (mdb/with-stored-rows-scope (order-columns database)))))
         (copy.tu/exec! (:details database) "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN BY_TABLE INT")
         (let [table-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")]
           (with-synchronous-quick-tasks!
             #(mt/user-http-request :crowberto :post 200 (format "table/%d/sync_schema" table-id))))
         (testing "the Table route describes the copy of that table"
           (is (= #{"ID" "TOTAL" "EXTRA" "ADDED" "BY_TABLE"} (order-columns database)))))))))
