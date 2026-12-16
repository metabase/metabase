(ns metabase-enterprise.workspaces.worktree-workspace-test
  "The workspace of a remote sync worktree on an instance that is not a workspace, with a provisioner that touches no
  warehouse: the first transform run of the worktree on a Database makes it, later runs reuse it, the worktree's
  connections use its login, the delete of the worktree tears it down, and the workspace-manager API does not show
  it. Some tests insert the rows of the workspace, as the instance that made it hands it over.
  [[metabase-enterprise.workspaces.worktree-workspace-e2e-test]] runs the same on real warehouses."
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.transforms-python.python-runner :as python-runner]
   [metabase-enterprise.transforms-python.s3 :as s3]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as ws.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms-base.workspace-hooks :as workspace-hooks]
   [metabase.util :as u]
   [methodical.core :as methodical]
   [toucan2.connection :as t2.conn]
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

(defn- provisioner
  "A provisioner that touches no warehouse and gives each workspace database the login `ws_user` and the namespace
  `mb__isolation_wt`, or with `per-row?` a login and a namespace named by the id of the WorkspaceDatabase. It calls
  `on-init` at each provisioning, `on-grant` at each grant, and `on-destroy` at each teardown."
  [{:keys [on-init on-grant on-destroy per-row?]
    :or   {on-init (constantly nil) on-grant (constantly nil) on-destroy (constantly nil)}}]
  (reify provisioning/Provisioner
    (details [_ _ _ {wsd-id :id}]
      (if per-row?
        {:schema (str "mb__isolation_wt" wsd-id) :database_details {:user (str "ws_user_" wsd-id) :password "ws-secret"}}
        {:schema "mb__isolation_wt" :database_details {:user "ws_user" :password "ws-secret"}}))
    (init! [_ _ _ _] (on-init))
    (grant! [_ _ _ _ _] (on-grant))
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ _ _] (on-destroy))))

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
  one that does not (`:off`), each with a table in `public`. Rows are committed, as the provisioning of a workspace
  commits its own; the worktree, and so its workspace, is deleted after."
  [f]
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/RemoteSyncWorktree {wt :id}  {:branch (mt/random-name)}
                   :model/Database           {a :id}   {:engine   :postgres
                                                        :details  login
                                                        :settings {:database-enable-workspaces true}}
                   :model/Database           {b :id}   {:engine   :postgres
                                                        :details  login
                                                        :settings {:database-enable-workspaces true}}
                   :model/Database           {off :id} {:engine :postgres :details login}
                   :model/Table              _         {:db_id a :schema "public" :active true}
                   :model/Table              _         {:db_id b :schema "public" :active true}
                   :model/Table              _         {:db_id off :schema "public" :active true}]
      (try
        (f {:wt wt :a a :b b :off off})
        (finally
          (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
            (when (t2/exists? :model/RemoteSyncWorktree :id wt)
              (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))))))

(deftest the-first-run-makes-the-workspace-and-later-runs-reuse-it-test
  (do-with-worktree!
   (fn [{:keys [wt a b]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (testing "the default worktree gets no workspace"
         (ws/ensure-worktree-workspace! a)
         (is (= [] (t2/select :model/Workspace :worktree_id [:not= nil]))))
       (testing "the first run on a Database makes the worktree's workspace with it"
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
         (is (=? [{:id pos-int? :database-ids #{a}}] (worktree-workspaces wt)))
         (is (= :provisioned (t2/select-one-fn :status :model/WorkspaceDatabase :database_id a))))
       (let [[{ws-id :id}] (worktree-workspaces wt)]
         (testing "a later run on it reuses the workspace"
           (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
           (is (= [{:id ws-id :database-ids #{a}}] (worktree-workspaces wt))))
         (testing "the first run on another Database adds it to the workspace"
           (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! b))
           (is (= [{:id ws-id :database-ids #{a b}}] (worktree-workspaces wt)))))))))

(deftest a-run-that-can-not-have-a-workspace-is-refused-test
  (do-with-worktree!
   (fn [{:keys [wt a off]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (testing "a Database that does not allow workspaces"
         (is (thrown-with-msg? ExceptionInfo #"doesn't allow workspaces.*Turn on workspaces for the Database"
                               (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! off))))
         (is (= [] (worktree-workspaces wt))))
       (testing "a Database whose driver can't have workspaces, where turning them on would fail"
         (mt/with-temp [:model/Database {h2 :id} {:engine :h2 :details {:db "mem:worktree-workspace-test"}}]
           (is (thrown-with-msg? ExceptionInfo #"can't have workspaces.*Run the transform in the default worktree"
                                 (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! h2)))))
         (is (= [] (worktree-workspaces wt))))
       (testing "without the workspaces feature nothing is made, and the run's write connections are refused"
         (mt/with-premium-features #{:transforms-basic}
           (ws.tu/in-worktree wt #(workspace-hooks/ensure-workspace! a))
           (is (false? (ws.tu/in-worktree wt transforms-base.u/worktree-runs-transforms?)))
           (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                                 (ws.tu/in-worktree wt #(driver.conn/with-transform-run-connection
                                                          (driver.conn/effective-details (driver.u/lib-database a)))))))
         (is (= [] (worktree-workspaces wt))))
       (testing "on a workspace instance, which is given its workspaces"
         (ws.tu/with-workspace-mode
           (is (thrown-with-msg? ExceptionInfo #"only the default worktree runs transforms.*Run this transform in the default worktree"
                                 (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))))
         (is (= [] (worktree-workspaces wt))))))))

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

(deftest a-first-run-refuses-a-login-in-the-additional-options-test
  (do-with-worktree!
   (fn [{:keys [wt b]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (t2/update! :model/Database :id b {:details (assoc login :additional-options "ssl=true&user=admin")})
       (is (thrown-with-msg? ExceptionInfo #"sets user in its additional JDBC connection options"
                             (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! b))))
       (is (= [] (worktree-workspaces wt)))))))

(deftest a-failed-provisioning-leaves-no-rows-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-init #(throw (ex-info "no warehouse" {}))})]
       (is (thrown-with-msg? ExceptionInfo #"no warehouse"
                             (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))))
       (is (= [] (worktree-workspaces wt)))
       (is (= [] (t2/select :model/WorkspaceDatabase :database_id a)))))))

(deftest racing-first-runs-make-one-workspace-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (let [inits (atom 0)]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-init (fn []
                                                                                   (swap! inits inc)
                                                                                   (Thread/sleep 300))})]
         (let [runs (doall (repeatedly 3 #(future (ws.tu/in-worktree wt (fn [] (ws/ensure-worktree-workspace! a))))))]
           (run! deref runs))
         (is (=? [{:id pos-int? :database-ids #{a}}] (worktree-workspaces wt)))
         (is (= 1 @inits)))))))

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
       (testing "a worktree runs transforms on an instance that makes the workspaces of its worktrees"
         (is (true? (runs?))))
       (testing "and on a workspace instance only when the worktree has a workspace"
         (ws.tu/with-workspace-mode
           (is (false? (runs?)))))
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

(deftest the-delete-of-the-worktree-tears-the-workspace-down-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (let [destroyed (atom 0)]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-destroy #(swap! destroyed inc)})]
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
         (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))
       (is (= 1 @destroyed))
       (is (= [] (worktree-workspaces wt)))
       (is (= [] (t2/select :model/WorkspaceDatabase :database_id a)))
       (is (not (t2/exists? :model/RemoteSyncWorktree :id wt)))))))

(deftest a-failed-teardown-keeps-the-worktree-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))
     (let [[{ws-id :id}] (worktree-workspaces wt)]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-destroy #(throw (ex-info "Connection refused" {}))})]
         (is (thrown-with-msg? ExceptionInfo #"could not be torn down, so no worktree was deleted. Deleting again tries the teardown again: .*Connection refused"
                               (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))
       (is (t2/exists? :model/RemoteSyncWorktree :id wt))
       (is (= [ws-id] (map :id (worktree-workspaces wt))))))))

(defn- next-run!
  "Run [[ws/ensure-worktree-workspace!]] in the worktree with `worktree-id` for the Database with `db-id` with a
  provisioner that works: `:ok`, or the exception that the run throws."
  [worktree-id db-id]
  (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
    (try
      (ws.tu/in-worktree worktree-id #(ws/ensure-worktree-workspace! db-id))
      :ok
      (catch ExceptionInfo e
        e))))

(deftest a-run-after-a-failed-provisioning-repairs-the-workspace-test
  (testing "control: after a provisioning that failed and cleaned up, the next run provisions the Database"
    (do-with-worktree!
     (fn [{:keys [wt a]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-grant #(throw (ex-info "grant failed" {}))})]
         (is (thrown? ExceptionInfo (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))))
       (is (= :ok (next-run! wt a)))
       (is (= #{:provisioned} (t2/select-fn-set :status :model/WorkspaceDatabase :database_id a))))))
  (testing "after a provisioning that failed and whose cleanup failed too"
    (do-with-worktree!
     (fn [{:keys [wt a]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-grant   #(throw (ex-info "grant failed" {}))
                                                                        :on-destroy #(throw (ex-info "destroy failed" {}))})]
         (is (thrown? ExceptionInfo (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))))
       (is (= #{:teardown_failed} (t2/select-fn-set :status :model/WorkspaceDatabase :database_id a)))
       (testing "the next run makes the workspace again"
         (is (= :ok (next-run! wt a)))
         (is (=? [{:id pos-int? :database-ids #{a}}] (worktree-workspaces wt)))
         (is (= #{:provisioned} (t2/select-fn-set :status :model/WorkspaceDatabase :database_id a)))))))
  (testing "a Database whose provisioning failed in a workspace with another Database is removed and added again"
    (do-with-worktree!
     (fn [{:keys [wt a b]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))
       (let [[{ws-id :id}] (worktree-workspaces wt)]
         (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-grant   #(throw (ex-info "grant failed" {}))
                                                                          :on-destroy #(throw (ex-info "destroy failed" {}))})]
           (is (thrown? ExceptionInfo (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! b)))))
         (is (= #{:teardown_failed} (t2/select-fn-set :status :model/WorkspaceDatabase :database_id b)))
         (is (= :ok (next-run! wt b)))
         (is (= [{:id ws-id :database-ids #{a b}}] (worktree-workspaces wt)))
         (is (= #{:provisioned} (t2/select-fn-set :status :model/WorkspaceDatabase :workspace_id ws-id)))))))
  (testing "a provisioning that is still running is left to it"
    (do-with-worktree!
     (fn [{:keys [wt a]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))
       (t2/update! :model/WorkspaceDatabase :database_id a {:status :provisioning :updated_at (t/offset-date-time)})
       (let [result (next-run! wt a)]
         (is (instance? ExceptionInfo result))
         (is (=? {:status-code 409 :error-code "workspace_busy"} (ex-data result))))
       (is (= #{:provisioning} (t2/select-fn-set :status :model/WorkspaceDatabase :database_id a)))
       (t2/update! :model/WorkspaceDatabase :database_id a {:status :provisioned}))))
  (testing "a provisioning that stopped more than the in-flight window ago is made again"
    (do-with-worktree!
     (fn [{:keys [wt a]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a)))
       (t2/update! :model/WorkspaceDatabase :database_id a {:status     :provisioning
                                                            :updated_at (t/minus (t/offset-date-time) (t/minutes 20))})
       (is (= :ok (next-run! wt a)))
       (is (= #{:provisioned} (t2/select-fn-set :status :model/WorkspaceDatabase :database_id a)))))))

(defn- remap!
  "Record in the worktree with `worktree-id` a remapping of `public.orders` of the Database with `db-id` into the
  namespace that [[provisioner]] gives."
  [worktree-id db-id]
  (ws.tu/in-worktree worktree-id
                     #(ws.table-remapping/add-mapping! db-id
                                                       {:db "" :schema "public" :table "orders"}
                                                       {:db "" :schema "mb__isolation_wt" :table "public__orders"})))

(defn- worktree-remappings
  "The ids of the Databases of the remappings of the worktree with `worktree-id`."
  [worktree-id]
  (mdb/with-all-worktrees-scope
    (set (t2/select-fn-set :database_id :model/TableRemapping :worktree_id worktree-id))))

(deftest a-failed-worktree-delete-leaves-no-remapping-into-a-dropped-workspace-test
  (testing "the teardown succeeds and the delete's transaction fails"
    (do-with-worktree!
     (fn [{:keys [wt a]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
         (remap! wt a)
         (is (= #{a} (worktree-remappings wt)))
         (mt/with-dynamic-fn-redefs [remote-sync.db/delete-worktrees! (fn [_] (throw (ex-info "the app DB failed" {})))]
           (is (thrown-with-msg? ExceptionInfo #"the app DB failed"
                                 (remote-sync-worktree/delete-remote-sync-worktrees! [wt])))))
       (is (t2/exists? :model/RemoteSyncWorktree :id wt))
       (is (= [] (worktree-workspaces wt)))
       (testing "the worktree has no remapping into the dropped namespace"
         (is (= #{} (worktree-remappings wt)))))))
  (testing "the teardown of the second of two Databases fails"
    (do-with-worktree!
     (fn [{:keys [wt a b]}]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
         (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! b))
         (remap! wt a)
         (remap! wt b))
       (let [destroys (atom 0)]
         (with-redefs [provisioning/dispatching-provisioner
                       (provisioner {:on-destroy #(when (= 2 (swap! destroys inc))
                                                    (throw (ex-info "Connection refused" {})))})]
           (is (thrown-with-msg? ExceptionInfo #"could not be torn down"
                                 (remote-sync-worktree/delete-remote-sync-worktrees! [wt])))))
       (let [[{kept :database-ids}] (worktree-workspaces wt)]
         (is (= 1 (count kept)))
         (testing "the worktree has no remapping into a namespace that the teardown dropped, or tried to drop"
           (is (= #{} (worktree-remappings wt)))))))))

(deftest a-run-during-a-worktree-delete-does-not-fail-the-delete-on-a-foreign-key-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
       (let [delete-worktrees! (mt/original-fn #'remote-sync.db/delete-worktrees!)
             run               (promise)
             outcome           (mt/with-dynamic-fn-redefs [remote-sync.db/delete-worktrees!
                                                           (fn [ids]
                                                             ;; a first run of the worktree, on an app DB connection of its own,
                                                             ;; after the teardown and before the delete of the worktree
                                                             (let [f (future
                                                                       (binding [t2.conn/*current-connectable* nil]
                                                                         (try
                                                                           (ws.tu/in-worktree wt #(ws/ensure-worktree-workspace! a))
                                                                           :ok
                                                                           (catch Throwable t
                                                                             t))))]
                                                               (deliver run f)
                                                               (deref f 5000 :waiting))
                                                             (delete-worktrees! ids))]
                                 (try
                                   (remote-sync-worktree/delete-remote-sync-worktrees! [wt])
                                   :deleted
                                   (catch Throwable t
                                     t)))]
         (is (not= :timeout (deref @run 30000 :timeout)))
         (testing "the delete deletes the worktree, or refuses with an error of its own"
           (when-not (= :deleted outcome)
             (is (not (re-find #"(?i)foreign key" (str (ex-message outcome)))))
             (is (int? (:status-code (ex-data outcome)))))))))))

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
           (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
             (remote-sync-worktree/delete-remote-sync-worktrees! [wt-2]))))))))
