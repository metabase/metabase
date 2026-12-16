(ns metabase-enterprise.workspaces.worktree-workspace-test
  "The workspace of a remote sync worktree, whose rows the tests insert as the instance that made the workspace hands
  it over: the worktree's connections use its login, the delete of the worktree deletes its rows, and the
  workspace-manager API does not show it. [[metabase-enterprise.workspaces.worktree-workspace-e2e-test]] runs the
  worktree on real warehouses."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.transforms-python.python-runner :as python-runner]
   [metabase-enterprise.transforms-python.s3 :as s3]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.util :as u]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.pipeline :as t2.pipeline])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (thunk))))

(def ^:private login
  "The login keys of the Databases of these tests."
  {:host "warehouse.example" :port 5432 :dbname "wh" :user "admin" :password "admin-secret"})

(defn- hand-workspace!
  "Give the worktree with `worktree-id` a provisioned workspace for the Databases with `db-ids`, with the login `ws_user`
  and the namespace `mb__isolation_wt`, or with `per-worktree?` a login and a namespace named by the worktree. Returns
  the id of the Workspace."
  [worktree-id db-ids & {:keys [per-worktree?]}]
  (ws.tu/insert-worktree-workspace!
   worktree-id
   (for [db-id db-ids]
     (if per-worktree?
       {:database_id      db-id
        :output_namespace (str "mb__isolation_wt" worktree-id)
        :database_details {:user (str "ws_user_" worktree-id) :password "ws-secret"}}
       {:database_id      db-id
        :output_namespace "mb__isolation_wt"
        :database_details {:user "ws_user" :password "ws-secret"}}))))

(defn- worktree-workspaces
  "The Workspace rows of the worktree with `worktree-id`, each with the ids of its Databases."
  [worktree-id]
  (for [{:keys [id]} (t2/select :model/Workspace :worktree_id worktree-id {:order-by [:id]})]
    {:id           id
     :database-ids (t2/select-fn-set :database_id :model/WorkspaceDatabase :workspace_id id)}))

(defn- do-with-worktree!
  "Call `f` with a map of the ids of a remote sync worktree `:wt`, two Databases that allow workspaces (`:a`, `:b`) and
  one that does not (`:off`), each with a table in `public`. The delete of the worktree after deletes the rows of its
  workspace, before the delete of the Databases."
  [f]
  (mt/with-temp [:model/Database           {a :id}   {:engine   :postgres
                                                      :details  login
                                                      :settings {:database-enable-workspaces true}}
                 :model/Database           {b :id}   {:engine   :postgres
                                                      :details  login
                                                      :settings {:database-enable-workspaces true}}
                 :model/Database           {off :id} {:engine :postgres :details login}
                 :model/Table              _         {:db_id a :schema "public" :active true}
                 :model/Table              _         {:db_id b :schema "public" :active true}
                 :model/Table              _         {:db_id off :schema "public" :active true}
                 :model/RemoteSyncWorktree {wt :id}  {:branch (mt/random-name)}]
    (try
      (f {:wt wt :a a :b b :off off})
      (finally
        (sql-jdbc.conn/invalidate-worktree-pools! wt)))))

(deftest a-login-in-the-additional-options-of-a-database-is-refused-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (hand-workspace! wt [a])
     (testing "control: without a login in the options, the worktree connects with the workspace login"
       (is (= "ws_user" (:user (ws.tu/in-worktree wt #(driver.conn/effective-details (driver.u/lib-database a)))))))
     (testing "a login in the options refuses every connection of the worktree to the Database"
       (t2/update! :model/Database :id a {:details (assoc login :additional-options "user=admin")})
       (is (thrown-with-msg? ExceptionInfo #"sets user in its additional JDBC connection options"
                             (ws.tu/in-worktree wt #(driver.conn/effective-details (driver.u/lib-database a)))))
       (is (thrown-with-msg? ExceptionInfo #"sets user in its additional JDBC connection options"
                             (ws.tu/in-worktree wt #(driver.conn/with-transform-run-connection
                                                      (driver.conn/effective-details (driver.u/lib-database a))))))
       (testing "while the default worktree connects as before"
         (is (= "admin" (:user (driver.conn/effective-details (driver.u/lib-database a))))))))))

(deftest the-worktree-connects-with-the-workspace-login-test
  (do-with-worktree!
   (fn [{:keys [wt a off]}]
     (let [database driver.u/lib-database
           details  (fn [db-id]
                      (select-keys (driver.conn/effective-details (database db-id))
                                   [:host :user :password ::driver.conn/worktree-id]))]
       (hand-workspace! wt [a])
       (testing "the worktree connects to the Database with the login of its workspace"
         (is (= {:host "warehouse.example" :user "ws_user" :password "ws-secret" ::driver.conn/worktree-id wt}
                (ws.tu/in-worktree wt #(details a)))))
       (testing "the default worktree, and the worktree for a Database without its workspace, with the Database's login"
         (is (= {:host "warehouse.example" :user "admin" :password "admin-secret"}
                (details a)
                (ws.tu/in-worktree wt #(details off)))))
       (testing "a transform run of the worktree gets write connections for the Database of its workspace"
         (is (= "ws_user"
                (ws.tu/in-worktree wt #(driver.conn/with-transform-run-connection
                                         (driver.conn/with-transform-connection
                                           (:user (driver.conn/effective-details (database a)))))))))
       (testing "and for no other Database"
         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                               (ws.tu/in-worktree wt #(driver.conn/with-transform-run-connection
                                                        (driver.conn/effective-details (database off)))))))
       (testing "a write connection outside a transform run stays refused, also for the Database of the workspace"
         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                               (ws.tu/in-worktree wt #(driver.conn/with-write-connection
                                                        (driver.conn/effective-details (database a))))))
         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                               (ws.tu/in-worktree wt #(driver.conn/with-transform-connection
                                                        (driver.conn/effective-details (database a)))))))))))

(deftest the-worktree-runs-transforms-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (let [runs? #(ws.tu/in-worktree wt transforms-base.u/worktree-runs-transforms?)]
       (testing "a worktree without a workspace runs no transform"
         (is (false? (runs?))))
       (hand-workspace! wt [a])
       (testing "a worktree with a workspace runs transforms"
         (is (true? (runs?)))
         (testing "on a workspace instance too"
           (ws.tu/with-workspace-mode
             (is (true? (runs?))))))
       (testing "without the workspaces feature no transform runs"
         (mt/with-premium-features #{:transforms-basic}
           (is (false? (runs?)))))))))

(deftest the-manager-api-does-not-show-a-worktree-workspace-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (let [ws-id (hand-workspace! wt [a])]
       (mt/with-temp [:model/Workspace {other-id :id} {:name "Another instance's"}]
         (testing "the list"
           (let [ids (set (map :id (mt/user-http-request :crowberto :get 200 "ee/workspace-manager/")))]
             (is (contains? ids other-id))
             (is (not (contains? ids ws-id)))))
         (testing "a get, a change and a delete"
           (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" other-id))
           (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id))
           (mt/user-http-request :crowberto :put 404 (str "ee/workspace-manager/" ws-id) {:name "Renamed"})
           (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id "/config"))
           (mt/user-http-request :crowberto :delete 404 (str "ee/workspace-manager/" ws-id))
           (is (= [ws-id] (map :id (worktree-workspaces wt))))))))))

(defn- select-one
  "The rows of `SELECT 1` on the Database with `db-id`, as this thread reads them."
  [db-id]
  (-> (qp/process-query {:database db-id :type :native :native {:query "SELECT 1 AS X"}})
      :data :rows))

(defn- do-with-h2-worktree-workspace!
  "Call `f` with the id of a remote sync worktree and the id of a Database of an H2 warehouse that the worktree has a
  provisioned workspace for, whose login is the Database's own."
  [f]
  (mt/with-premium-features #{:workspaces :transforms-basic :remote-sync}
    (mt/with-temp [:model/RemoteSyncWorktree {wt :id} {:branch (mt/random-name)}]
      (copy.tu/do-with-warehouse!
       ["CREATE TABLE PUBLIC.T (ID INT)"]
       (fn [{db-id :id}]
         (mt/with-temp [:model/Workspace         {ws-id :id} {:name        "w"
                                                              :creator_id  (mt/user->id :crowberto)
                                                              :worktree_id wt}
                        :model/WorkspaceDatabase _           {:workspace_id     ws-id
                                                              :database_id      db-id
                                                              :database_details {}
                                                              :output_namespace "mb__isolation_ws"
                                                              :input_schemas    ["PUBLIC"]
                                                              :status           :provisioned}]
           (try
             (f wt db-id)
             (finally
               (sql-jdbc.conn/invalidate-worktree-pools! wt)))))))))

(defn- copy-source-rows!
  "The number of rows of the Table with `table-id` that a Python transform run copies to shared storage, as it does for
  a source table, in the connection scopes of a run."
  [table-id]
  (let [uploaded (atom {})]
    (mt/with-dynamic-fn-redefs [s3/upload-file (fn [_client _bucket path file]
                                                 (swap! uploaded assoc path (slurp file)))]
      (driver.conn/with-transform-run-connection
        (driver.conn/with-transform-connection
          (python-runner/copy-tables-to-s3! {:shared-storage {:s3-client   nil
                                                              :bucket-name "bucket"
                                                              :objects     {[:table table-id :data]     {:path "data"}
                                                                            [:table table-id :manifest] {:path "manifest"}}}
                                             :source         {:source-tables [{:alias "t" :table_id table-id}]}}))))
    (count (str/split-lines (get @uploaded "data")))))

(deftest a-run-of-the-worktree-reads-a-source-on-another-database-test
  (do-with-h2-worktree-workspace!
   (fn [wt _db-id]
     (testing "control: a run of the default worktree reads a source on another Database"
       (is (= 100 (copy-source-rows! (mt/id :venues)))))
     (testing "a run of the worktree reads a source on a Database that it has no workspace for"
       (is (= 100 (ws.tu/in-worktree wt #(copy-source-rows! (mt/id :venues))))))
     (testing "a write to that Database stays refused, also where the run reads its sources"
       (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                             (ws.tu/in-worktree wt #(driver.conn/with-transform-run-connection
                                                      (driver.conn/with-transform-source-connection
                                                        (driver.conn/with-write-connection
                                                          (driver.conn/effective-details (driver.u/lib-database (mt/id)))))))))))))

(defn- workspace-database-reads
  "The number of app DB statements that read the `workspace_database` table while `thunk` runs."
  [thunk]
  (let [reads (atom 0)]
    (methodical/add-aux-method-with-unique-key!
     #'t2.pipeline/transduce-execute-with-connection
     :around :default
     (fn [next-method rf conn query-type model query]
       (when (and (sequential? query)
                  (string? (first query))
                  (str/includes? (u/lower-case-en (first query)) "workspace_database"))
         (swap! reads inc))
       (next-method rf conn query-type model query))
     ::workspace-database-reads)
    (try
      (thunk)
      (finally
        (methodical/remove-aux-method-with-unique-key!
         #'t2.pipeline/transduce-execute-with-connection
         :around :default
         ::workspace-database-reads)))
    @reads))

(deftest a-query-of-the-worktree-reads-its-workspace-once-test
  (do-with-h2-worktree-workspace!
   (fn [wt db-id]
     (testing "control: a read of the workspace row is counted"
       (is (= 1 (workspace-database-reads #(ws.db/worktree-workspace-database wt db-id)))))
     (testing "control: the query works in the worktree"
       (is (= [[1]] (ws.tu/in-worktree wt #(select-one db-id)))))
     (testing "one query of the worktree reads the worktree's workspace rows at most once"
       (is (>= 1 (ws.tu/in-worktree wt #(workspace-database-reads (fn [] (select-one db-id))))))))))

(deftest two-worktrees-work-in-workspaces-of-their-own-at-once-test
  (do-with-worktree!
   (fn [{wt-1 :wt :keys [a]}]
     (mt/with-temp [:model/RemoteSyncWorktree {wt-2 :id} {:branch (mt/random-name)}]
       (try
         (doseq [wt [wt-1 wt-2]]
           (hand-workspace! wt [a] :per-worktree? true))
         (doseq [wt [wt-1 wt-2]]
           (ws.tu/in-worktree wt #(ws.table-remapping/add-mapping! a
                                                                   {:db "" :schema "public" :table "orders"}
                                                                   {:db     ""
                                                                    :schema (:schema (ws/db-workspace-namespace a))
                                                                    :table  "public__orders"})))
         (let [seen (fn [wt]
                      (ws.tu/in-worktree wt (fn []
                                              (let [database (driver.u/lib-database a)
                                                    details  (driver.conn/effective-details database)]
                                                {:namespace  (:schema (ws/db-workspace-namespace a))
                                                 :login      (:user details)
                                                 :worktree   (::driver.conn/worktree-id details)
                                                 :pool-key   (#'sql-jdbc.conn/swap-cache-key database details)
                                                 :remappings (set (map :schema (vals (ws.table-remapping/all-mappings-for-db a))))}))))
               one  (seen wt-1)
               two  (seen wt-2)]
           (testing "each worktree has a workspace of its own"
             (is (=? [{:database-ids #{a}}] (worktree-workspaces wt-1)))
             (is (=? [{:database-ids #{a}}] (worktree-workspaces wt-2)))
             (is (not= (worktree-workspaces wt-1) (worktree-workspaces wt-2))))
           (testing "each worktree connects with its own login and pool, and follows its own remappings"
             (is (=? {:namespace #"mb__isolation_wt\d+" :login #"ws_user_\d+" :worktree wt-1} one))
             (is (=? {:namespace #"mb__isolation_wt\d+" :login #"ws_user_\d+" :worktree wt-2} two))
             (is (= #{(:namespace one)} (:remappings one)))
             (is (= #{(:namespace two)} (:remappings two)))
             (doseq [k [:namespace :login :pool-key]]
               (is (not= (k one) (k two)) (str k)))))
         (testing "the default worktree uses neither"
           (is (= {:namespace nil :login "admin" :worktree nil}
                  {:namespace (:schema (ws/db-workspace-namespace a))
                   :login     (:user (driver.conn/effective-details (driver.u/lib-database a)))
                   :worktree  (::driver.conn/worktree-id (driver.conn/effective-details (driver.u/lib-database a)))})))
         (finally
           (sql-jdbc.conn/invalidate-worktree-pools! wt-2)))))))

(deftest the-delete-of-the-worktree-deletes-its-workspace-rows-test
  (mt/with-temp [:model/Database           {a :id}     {:engine   :postgres
                                                        :details  login
                                                        :settings {:database-enable-workspaces true}}
                 :model/RemoteSyncWorktree {wt :id}    {:branch (mt/random-name)}
                 :model/RemoteSyncWorktree {other :id} {:branch (mt/random-name)}]
    (let [ws-id       (hand-workspace! wt [a])
          other-ws-id (hand-workspace! other [a])]
      (remote-sync-worktree/delete-remote-sync-worktrees! [wt])
      (is (not (t2/exists? :model/RemoteSyncWorktree :id wt)))
      (testing "the worktree's Workspace and WorkspaceDatabase rows are deleted with it"
        (is (not (t2/exists? :model/Workspace :id ws-id)))
        (is (not (t2/exists? :model/WorkspaceDatabase :workspace_id ws-id))))
      (testing "the workspace of another worktree stays"
        (is (t2/exists? :model/Workspace :id other-ws-id :worktree_id other))
        (is (t2/exists? :model/WorkspaceDatabase :workspace_id other-ws-id))))))
