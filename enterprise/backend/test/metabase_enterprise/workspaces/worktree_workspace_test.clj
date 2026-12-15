(ns metabase-enterprise.workspaces.worktree-workspace-test
  "The workspace of a remote sync worktree on an instance that is not a workspace, with a provisioner that touches no
  warehouse: the first transform run of the worktree on a Database makes it, later runs reuse it, the worktree's
  connections use its login, the delete of the worktree tears it down, and the workspace-manager API does not show
  it. [[metabase-enterprise.workspaces.worktree-workspace-e2e-test]] runs the same on real warehouses."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase.app-db.core :as mdb]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [toucan2.core :as t2])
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
  "A provisioner that touches no warehouse and gives each workspace database the login `ws_user`. It calls `on-init`
  at each provisioning, and `on-destroy` at each teardown."
  [{:keys [on-init on-destroy] :or {on-init (constantly nil) on-destroy (constantly nil)}}]
  (reify provisioning/Provisioner
    (details [_ _ _ _] {:schema "mb__isolation_wt" :database_details {:user "ws_user" :password "ws-secret"}})
    (init! [_ _ _ _] (on-init))
    (grant! [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ _ _] (on-destroy))))

(defn- in-worktree
  "Call `thunk` as crowberto in the remote sync worktree with `worktree-id`."
  [worktree-id thunk]
  (mt/with-current-user (mt/user->id :crowberto)
    (mdb/do-with-worktree-scope {:type :worktree :worktree-id worktree-id} thunk)))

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
         (in-worktree wt #(ws/ensure-worktree-workspace! a))
         (is (=? [{:id pos-int? :database-ids #{a}}] (worktree-workspaces wt)))
         (is (= :provisioned (t2/select-one-fn :status :model/WorkspaceDatabase :database_id a))))
       (let [[{ws-id :id}] (worktree-workspaces wt)]
         (testing "a later run on it reuses the workspace"
           (in-worktree wt #(ws/ensure-worktree-workspace! a))
           (is (= [{:id ws-id :database-ids #{a}}] (worktree-workspaces wt))))
         (testing "the first run on another Database adds it to the workspace"
           (in-worktree wt #(ws/ensure-worktree-workspace! b))
           (is (= [{:id ws-id :database-ids #{a b}}] (worktree-workspaces wt)))))))))

(deftest a-run-that-can-not-have-a-workspace-is-refused-test
  (do-with-worktree!
   (fn [{:keys [wt a off]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (testing "a Database that does not allow workspaces"
         (is (thrown-with-msg? ExceptionInfo #"doesn't allow workspaces"
                               (in-worktree wt #(ws/ensure-worktree-workspace! off))))
         (is (= [] (worktree-workspaces wt))))
       (testing "without the workspaces feature nothing is made, and the run's write connections are refused"
         (mt/with-premium-features #{:transforms-basic}
           (in-worktree wt #(ws/ensure-worktree-workspace! a))
           (is (false? (in-worktree wt transforms-base.u/worktree-runs-transforms?))))
         (is (= [] (worktree-workspaces wt))))
       (testing "on a workspace instance, which is given its workspaces"
         (mt/with-temporary-setting-values [workspaces-enabled true]
           (is (thrown-with-msg? ExceptionInfo #"This instance is a workspace"
                                 (in-worktree wt #(ws/ensure-worktree-workspace! a)))))
         (is (= [] (worktree-workspaces wt))))))))

(deftest a-failed-provisioning-leaves-no-rows-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-init #(throw (ex-info "no warehouse" {}))})]
       (is (thrown-with-msg? ExceptionInfo #"no warehouse"
                             (in-worktree wt #(ws/ensure-worktree-workspace! a))))
       (is (= [] (worktree-workspaces wt)))
       (is (= [] (t2/select :model/WorkspaceDatabase :database_id a)))))))

(deftest racing-first-runs-make-one-workspace-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (let [inits (atom 0)]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-init (fn []
                                                                                   (swap! inits inc)
                                                                                   (Thread/sleep 300))})]
         (let [runs (doall (repeatedly 3 #(future (in-worktree wt (fn [] (ws/ensure-worktree-workspace! a))))))]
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
       (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
         (in-worktree wt #(ws/ensure-worktree-workspace! a)))
       (testing "the worktree connects to the Database with the login of its workspace"
         (is (= {:host "warehouse.example" :user "ws_user" :password "ws-secret" ::driver.conn/worktree-id wt}
                (in-worktree wt #(details a)))))
       (testing "the default worktree, and the worktree for a Database without its workspace, with the Database's login"
         (is (= {:host "warehouse.example" :user "admin" :password "admin-secret"}
                (details a)
                (in-worktree wt #(details off)))))
       (testing "a transform run of the worktree gets write connections for the Database of its workspace"
         (is (= "ws_user"
                (in-worktree wt #(driver.conn/with-transform-run-connection
                                   (driver.conn/with-transform-connection
                                     (:user (driver.conn/effective-details (database a)))))))))
       (testing "and for no other Database"
         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                               (in-worktree wt #(driver.conn/with-transform-run-connection
                                                  (driver.conn/effective-details (database off)))))))
       (testing "a write connection outside a transform run stays refused, also for the Database of the workspace"
         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                               (in-worktree wt #(driver.conn/with-write-connection
                                                  (driver.conn/effective-details (database a))))))
         (is (thrown-with-msg? ExceptionInfo #"only be written to in the default worktree"
                               (in-worktree wt #(driver.conn/with-transform-connection
                                                  (driver.conn/effective-details (database a)))))))))))

(deftest the-worktree-runs-transforms-test
  (do-with-worktree!
   (fn [{:keys [wt]}]
     (testing "a worktree runs transforms on an instance that makes the workspaces of its worktrees"
       (is (true? (in-worktree wt transforms-base.u/worktree-runs-transforms?))))
     (testing "and on a workspace instance only when the worktree has a workspace"
       (mt/with-temporary-setting-values [workspaces-enabled true]
         (is (false? (in-worktree wt transforms-base.u/worktree-runs-transforms?))))))))

(deftest the-delete-of-the-worktree-tears-the-workspace-down-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (let [destroyed (atom 0)]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-destroy #(swap! destroyed inc)})]
         (in-worktree wt #(ws/ensure-worktree-workspace! a))
         (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))
       (is (= 1 @destroyed))
       (is (= [] (worktree-workspaces wt)))
       (is (= [] (t2/select :model/WorkspaceDatabase :database_id a)))
       (is (not (t2/exists? :model/RemoteSyncWorktree :id wt)))))))

(deftest a-failed-teardown-keeps-the-worktree-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (in-worktree wt #(ws/ensure-worktree-workspace! a)))
     (let [[{ws-id :id}] (worktree-workspaces wt)]
       (with-redefs [provisioning/dispatching-provisioner (provisioner {:on-destroy #(throw (ex-info "Connection refused" {}))})]
         (is (thrown-with-msg? ExceptionInfo #"could not be torn down, so the worktree is not deleted: .*Connection refused"
                               (remote-sync-worktree/delete-remote-sync-worktrees! [wt]))))
       (is (t2/exists? :model/RemoteSyncWorktree :id wt))
       (is (= [ws-id] (map :id (worktree-workspaces wt))))))))

(deftest the-manager-api-does-not-show-a-worktree-workspace-test
  (do-with-worktree!
   (fn [{:keys [wt a]}]
     (with-redefs [provisioning/dispatching-provisioner (provisioner {})]
       (in-worktree wt #(ws/ensure-worktree-workspace! a)))
     (let [[{ws-id :id}] (worktree-workspaces wt)]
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
