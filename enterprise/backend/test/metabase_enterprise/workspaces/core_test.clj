(ns metabase-enterprise.workspaces.core-test
  "Tests for the workspace programmatic API and lifecycle rules."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.encryption :as encryption]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [toucan2.connection :as t2.connection]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(defn- with-premium-feature [f]
  (mt/with-premium-features #{:workspaces}
    (f)))

(use-fixtures :each with-premium-feature)

;;; Stub provisioner: records calls but doesn't hit real drivers.
(defn- stub-provisioner []
  (reify provisioning/Provisioner
    (details [_ _ _ _]
      {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "stub_pass"}})
    (init! [_ _ _ _] nil)
    (grant! [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ _ _] nil)))

;;; ----------------------------------------------- CRUD -------------------------------------------------------

(deftest create-workspace-test
  (testing "create with name only (no databases)"
    (mt/with-model-cleanup [:model/Workspace]
      (let [ws (ws/create-workspace! {:name       "Test WS"
                                      :creator_id (mt/user->id :crowberto)})]
        (is (= "Test WS" (:name ws)))
        (is (empty? (:databases ws)))))))

(deftest get-and-list-test
  (testing "get returns nil for non-existent"
    (is (nil? (ws/get-workspace 999999))))
  (testing "get returns hydrated workspace"
    (mt/with-model-cleanup [:model/Workspace]
      (let [ws      (ws/create-workspace! {:name       "Get Test"
                                           :creator_id (mt/user->id :crowberto)})
            fetched (ws/get-workspace (:id ws))]
        (is (some? (:creator fetched)))
        (is (= [] (:databases fetched))))))
  (testing "list returns all"
    (mt/with-model-cleanup [:model/Workspace]
      (ws/create-workspace! {:name "A" :creator_id (mt/user->id :crowberto)})
      (ws/create-workspace! {:name "B" :creator_id (mt/user->id :crowberto)})
      (is (>= (count (ws/list-workspaces)) 2)))))

(deftest create-workspace-provisions-databases-test
  (testing "create-workspace! attaches and provisions the given databases"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}
                   :model/Database {ineligible-id :id} {:engine :postgres :details {}}]
      (mt/with-model-cleanup [:model/Workspace]
        (testing "an ineligible database is rejected"
          (is (thrown-with-msg? ExceptionInfo #"Workspaces are not enabled for this database"
                                (ws/create-workspace! {:name         "Nope"
                                                       :creator_id   (mt/user->id :crowberto)
                                                       :database_ids [ineligible-id]}))))
        (testing "a router or destination database is rejected, even with workspaces enabled"
          (mt/with-temp [:model/Database {router-id :id} {:engine   :postgres
                                                          :details  {}
                                                          :settings {:database-enable-workspaces true}}
                         :model/DatabaseRouter _ {:database_id router-id :user_attribute "db_name"}
                         :model/Database {destination-id :id} {:engine             :postgres
                                                               :details            {}
                                                               :router_database_id router-id
                                                               :settings           {:database-enable-workspaces true}}]
            (doseq [db-id [router-id destination-id]]
              (is (thrown-with-msg? ExceptionInfo #"Workspaces are not enabled for this database"
                                    (ws/create-workspace! {:name         "Routed"
                                                           :creator_id   (mt/user->id :crowberto)
                                                           :database_ids [db-id]}))))))
        (testing "a missing database is rejected"
          (is (thrown-with-msg? ExceptionInfo #"Database not found"
                                (ws/create-workspace! {:name         "Nope"
                                                       :creator_id   (mt/user->id :crowberto)
                                                       :database_ids [Integer/MAX_VALUE]}))))
        (testing "provisioning failure cleans up: databases torn down, workspace and rows deleted"
          (let [failing-provisioner (reify provisioning/Provisioner
                                      (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                                      (init!    [_ _ _ _]   (throw (ex-info "boom" {})))
                                      (grant!   [_ _ _ _ _] nil)
                                      (revoke! [_ _ _ _ _] nil)
                                      (destroy! [_ _ _ _]   nil))]
            (with-redefs [provisioning/dispatching-provisioner failing-provisioner]
              (is (thrown-with-msg? ExceptionInfo #"boom"
                                    (ws/create-workspace! {:name         "Boom"
                                                           :creator_id   (mt/user->id :crowberto)
                                                           :database_ids [db-id]}))))
            (is (not (t2/exists? :model/Workspace :name "Boom"))
                "the failed create must not leave a Workspace row behind")
            (is (not (t2/exists? :model/WorkspaceDatabase :database_id db-id))
                "the failed create must not leave WorkspaceDatabase rows behind")))
        (testing "init refusing a user that was already there: nothing is torn down, and no rows are left"
          (let [destroyed (atom 0)
                refusing  (reify provisioning/Provisioner
                            (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   (throw (ex-info "user exists" {:status-code        409
                                                                                 :workspace/cleanup? false})))
                            (grant!   [_ _ _ _ _] nil)
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ _ _]   (swap! destroyed inc)))]
            (with-redefs [provisioning/dispatching-provisioner refusing]
              (let [e (is (thrown-with-msg? ExceptionInfo #"user exists"
                                            (ws/create-workspace! {:name         "Refused"
                                                                   :creator_id   (mt/user->id :crowberto)
                                                                   :database_ids [db-id]})))]
                (is (=? {:status-code 409 :cleanup_required false} (ex-data e))
                    "the refused row is gone, so the teardown finds nothing and the 409 stands")))
            (is (zero? @destroyed)
                "destroy would drop the user init refused, which may belong to another parent")
            (is (not (t2/exists? :model/Workspace :name "Refused")))
            (is (not (t2/exists? :model/WorkspaceDatabase :database_id db-id)))))
        (testing "provision-workspace! deletes a refused row without a teardown, so a later delete has nothing to drop"
          (let [destroyed (atom 0)
                refusing  (reify provisioning/Provisioner
                            (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   (throw (ex-info "user exists" {:status-code        409
                                                                                 :workspace/cleanup? false})))
                            (grant!   [_ _ _ _ _] nil)
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ _ _]   (swap! destroyed inc)))
                ws        (ws/create-workspace! {:name "Refused later" :creator_id (mt/user->id :crowberto)})]
            (t2/insert! :model/WorkspaceDatabase {:workspace_id     (:id ws)
                                                  :database_id      db-id
                                                  :input_schemas    ["public"]
                                                  :database_details {}
                                                  :output_namespace ""
                                                  :status           :unprovisioned})
            (is (= 1 (provisioning/provision-workspace! (:id ws) refusing)))
            (is (not (t2/exists? :model/WorkspaceDatabase :workspace_id (:id ws))))
            (with-redefs [provisioning/dispatching-provisioner refusing]
              (is (nil? (ws/delete-workspace! (:id ws)))))
            (is (zero? @destroyed))))
        (testing "a grant error with :workspace/cleanup? false still tears down what init made, and keeps the row"
          (let [destroyed (atom 0)
                failing   (reify provisioning/Provisioner
                            (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   nil)
                            (grant!   [_ _ _ _ _] (throw (ex-info "grant failed" {:workspace/cleanup? false})))
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ _ _]   (swap! destroyed inc)))
                ws        (ws/create-workspace! {:name "Grant failed" :creator_id (mt/user->id :crowberto)})
                wsd-id    (t2/insert-returning-pk! :model/WorkspaceDatabase {:workspace_id     (:id ws)
                                                                             :database_id      db-id
                                                                             :input_schemas    ["public"]
                                                                             :database_details {}
                                                                             :output_namespace ""
                                                                             :status           :unprovisioned})]
            (is (= 1 (provisioning/provision-workspace! (:id ws) failing)))
            (is (= 1 @destroyed) "only init's error can say that nothing is left to tear down")
            (is (=? {:status :unprovisioned} (t2/select-one :model/WorkspaceDatabase :id wsd-id)))
            (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
              (is (nil? (ws/delete-workspace! (:id ws)))))))
        (testing "success: the attached database comes back :provisioned"
          (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
            (let [ws (ws/create-workspace! {:name         "Provisioned"
                                            :creator_id   (mt/user->id :crowberto)
                                            :database_ids [db-id]})]
              (is (=? [{:database_id   db-id
                        :input_schemas ["public"]
                        :status        :provisioned}]
                      (:databases ws))))))))))

(deftest create-workspace-cleanup-failure-test
  ;; Committed `with-temp`: the teardown-failure bookkeeping writes on a fresh autocommit connection, which cannot
  ;; see rows inside the default rollback-only `with-temp` transaction.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (testing "provisioning failure whose cleanup also fails keeps the workspace and throws, so that a later delete can retry"
          (let [wedged (reify provisioning/Provisioner
                         (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                         (init!    [_ _ _ _]   (throw (ex-info "boom" {:status-code 409})))
                         (grant!   [_ _ _ _ _] nil)
                         (revoke! [_ _ _ _ _] nil)
                         (destroy! [_ _ _ _]   (throw (ex-info "warehouse down" {}))))]
            (with-redefs [provisioning/dispatching-provisioner wedged]
              (let [e (is (thrown? ExceptionInfo
                                   (ws/create-workspace! {:name         "Wedged"
                                                          :creator_id   (mt/user->id :crowberto)
                                                          :database_ids [db-id]})))]
                (is (=? {:status-code 500 :cleanup_required true :message #"boom.*warehouse down"}
                        (ex-data e))
                    "two failures are a 500, and the kept workspace still needs a delete")))
            (let [ws (t2/select-one :model/Workspace :name "Wedged")]
              (is (some? ws)
                  "the workspace must be kept while any database row remains")
              (is (=? [{:status           :teardown_failed
                        :output_namespace "mb_iso_stub"
                        :database_details {:user "stub_user"}}]
                      (t2/select :model/WorkspaceDatabase :workspace_id (:id ws)))
                  "the row whose teardown failed is kept as :teardown_failed, with the identifiers the teardown used")
              ;; retry the teardown via delete once the warehouse is back
              (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                (is (nil? (ws/delete-workspace! (:id ws)))))
              (is (nil? (ws/get-workspace (:id ws)))))))))))

(defn- lock-that-fails-once
  "A stand-in for [[provisioning/do-with-workspace-database-lock]]. It throws on the `n`th lock of the row of the
  Database `db-id`, as a lock timeout does, and takes the real lock every other time."
  [db-id n]
  (let [lock! provisioning/do-with-workspace-database-lock
        locks (atom 0)]
    (fn [wsd-id thunk]
      (if (and (= db-id (t2/select-one-fn :database_id :model/WorkspaceDatabase :id wsd-id))
               (= n (swap! locks inc)))
        (throw (ex-info "lock timed out" {}))
        (lock! wsd-id thunk)))))

(defn- recording-provisioner-failing-init
  "A provisioner whose init throws \"boom\" for the Database `failing-db-id`. It records the ids of the Databases it
  destroys in the atom `destroyed`, and its destroy throws for the ids in `undestroyable`."
  [failing-db-id destroyed undestroyable]
  (reify provisioning/Provisioner
    (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
    (init!    [_ _ db _]  (when (= failing-db-id (:id db))
                            (throw (ex-info "boom" {:status-code 409}))))
    (grant!   [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ db _]
      (when (contains? undestroyable (:id db))
        (throw (ex-info "warehouse down" {})))
      (swap! destroyed conj (:id db)))))

(deftest create-workspace-cleanup-fails-before-the-destroy-test
  ;; Committed `with-temp`: the bookkeeping writes on a fresh autocommit connection.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (testing "a provisioned row whose teardown fails before the destroy is kept as :teardown_failed"
          (let [destroyed (atom #{})]
            ;; the first lock of the first database's row is its provisioning, the second is its teardown
            (with-redefs [provisioning/dispatching-provisioner          (recording-provisioner-failing-init db2-id destroyed #{})
                          provisioning/do-with-workspace-database-lock (lock-that-fails-once db1-id 2)]
              (let [e (is (thrown? ExceptionInfo
                                   (ws/create-workspace! {:name         "Lock lost"
                                                          :creator_id   (mt/user->id :crowberto)
                                                          :database_ids [db1-id db2-id]})))]
                (is (=? {:status-code 500 :cleanup_required true :message #"boom.*lock timed out"}
                        (ex-data e)))))
            (let [ws (t2/select-one :model/Workspace :name "Lock lost")]
              (is (some? ws))
              (is (=? [{:database_id      db1-id
                        :status           :teardown_failed
                        :output_namespace "mb_iso_stub"
                        :database_details {:user "stub_user"}}]
                      (t2/select :model/WorkspaceDatabase :workspace_id (:id ws)))
                  "a row left :provisioned would make the failed create look like a finished one")
              (is (= #{db2-id} @destroyed))
              (with-redefs [provisioning/dispatching-provisioner (recording-provisioner-failing-init nil destroyed #{})]
                (is (nil? (ws/delete-workspace! (:id ws)))))
              (is (= #{db1-id db2-id} @destroyed)
                  "the delete tears down the kept row"))))))))

(deftest create-workspace-cleanup-continues-past-a-never-started-row-test
  ;; Committed `with-temp`: the bookkeeping writes on a fresh autocommit connection.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}
                   :model/Database {db3-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db3-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        ;; the first database is provisioned, the second one's init fails, the third never starts
        (letfn [(create! [ws-name]
                  (try
                    (ws/create-workspace! {:name         ws-name
                                           :creator_id   (mt/user->id :crowberto)
                                           :database_ids [db1-id db2-id db3-id]})
                    nil
                    (catch ExceptionInfo e e)))
                (rows [ws-name]
                  (into {}
                        (map (juxt :database_id :status))
                        (t2/select :model/WorkspaceDatabase
                                   :workspace_id (t2/select-one-pk :model/Workspace :name ws-name))))
                (delete! [ws-name destroyed]
                  (with-redefs [provisioning/dispatching-provisioner (recording-provisioner-failing-init nil destroyed #{})]
                    (ws/delete-workspace! (t2/select-one-pk :model/Workspace :name ws-name))))]
          (testing "the lock of the never-started row fails"
            (let [destroyed (atom #{})
                  e         (with-redefs [provisioning/dispatching-provisioner          (recording-provisioner-failing-init db2-id destroyed #{})
                                          provisioning/do-with-workspace-database-lock (lock-that-fails-once db3-id 1)]
                              (create! "Never-started lock"))]
              (is (=? {:status-code 500 :cleanup_required true :message #"^boom; lock timed out$"}
                      (ex-data e))
                  "the create still answers the 500 that asks for a delete")
              (is (= "boom" (ex-message (ex-cause e)))
                  "the provisioning error stays the cause")
              (is (= ["lock timed out"] (map ex-message (.getSuppressed ^Throwable e)))
                  "the cleanup's error is attached as suppressed")
              (is (= {db3-id :never_started} (rows "Never-started lock"))
                  "no row is left :provisioning, and the other rows are gone")
              (is (= #{db1-id db2-id} @destroyed)
                  "the other databases are torn down, and the never-started one is not")
              (testing "a delete is not refused as busy"
                (is (nil? (delete! "Never-started lock" destroyed)))
                (is (= #{db1-id db2-id} @destroyed)
                    "the delete does not destroy the never-started database either"))))
          (testing "the teardown of the first row fails before the destroy"
            (let [destroyed (atom #{})
                  ;; the first lock of the first database's row is its provisioning, the second is its teardown
                  e         (with-redefs [provisioning/dispatching-provisioner          (recording-provisioner-failing-init db2-id destroyed #{})
                                          provisioning/do-with-workspace-database-lock (lock-that-fails-once db1-id 2)]
                              (create! "First row lock"))]
              (is (=? {:status-code 500 :cleanup_required true :message #"^boom; lock timed out$"}
                      (ex-data e)))
              (is (= "boom" (ex-message (ex-cause e))))
              (is (= ["lock timed out"] (map ex-message (.getSuppressed ^Throwable e))))
              (is (= {db1-id :teardown_failed} (rows "First row lock"))
                  "the cleanup went on to the rows after the one that failed: both are gone")
              (is (= #{db2-id} @destroyed))
              (testing "a delete is not refused as busy"
                (is (nil? (delete! "First row lock" destroyed)))
                (is (= #{db1-id db2-id} @destroyed)))))
          (testing "the delete of the never-started row fails, and so does another database's destroy"
            (let [destroyed   (atom #{})
                  delete-row! ws.db/delete-workspace-database!
                  e           (with-redefs [provisioning/dispatching-provisioner (recording-provisioner-failing-init db2-id destroyed #{db1-id})
                                            ws.db/delete-workspace-database!     (fn [wsd-id]
                                                                                   (if (= db3-id (t2/select-one-fn :database_id :model/WorkspaceDatabase :id wsd-id))
                                                                                     (throw (ex-info "app db down" {}))
                                                                                     (delete-row! wsd-id)))]
                                (create! "Never-started delete"))]
              (is (=? {:status-code 500 :cleanup_required true :message #"^boom; warehouse down; app db down$"}
                      (ex-data e)))
              (is (= "boom" (ex-message (ex-cause e))))
              (let [[^Throwable cleanup-e :as suppressed] (.getSuppressed ^Throwable e)]
                (is (= ["warehouse down; app db down"] (map ex-message suppressed))
                    "the cleanup's combined error is attached as suppressed")
                (is (= "warehouse down" (ex-message (ex-cause cleanup-e))))
                (is (= ["app db down"] (map ex-message (.getSuppressed cleanup-e)))))
              (is (= {db1-id :teardown_failed, db3-id :never_started} (rows "Never-started delete"))
                  "no row that is left is :provisioning or :provisioned")
              (is (= #{db2-id} @destroyed))
              (testing "a delete is not refused as busy"
                (is (nil? (delete! "Never-started delete" destroyed)))
                (is (= #{db1-id db2-id} @destroyed)
                    "the delete destroys the database whose destroy failed, and not the never-started one")))))))))

(deftest create-workspace-cleanup-cannot-set-a-status-test
  ;; Committed `with-temp`: the bookkeeping writes on a fresh autocommit connection.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}
                   :model/Database {db3-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db3-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (testing "when the cleanup of a row fails and its status cannot be set, the row keeps its status and the write's error is attached as suppressed"
          ;; The first database is provisioned, and its teardown fails before the destroy. The second one's init
          ;; fails. The third never starts, and the delete of its row fails.
          (let [delete-row! ws.db/delete-workspace-database!
                update-row! ws.db/update-workspace-database!
                e           (with-redefs [provisioning/dispatching-provisioner          (recording-provisioner-failing-init db2-id (atom #{}) #{})
                                          provisioning/do-with-workspace-database-lock (lock-that-fails-once db1-id 2)
                                          ws.db/delete-workspace-database!             (fn [wsd-id]
                                                                                         (if (= db3-id (t2/select-one-fn :database_id :model/WorkspaceDatabase :id wsd-id))
                                                                                           (throw (ex-info "app db down" {}))
                                                                                           (delete-row! wsd-id)))
                                          ws.db/update-workspace-database!             (fn [wsd-id changes]
                                                                                         (if (#{:teardown_failed :never_started} (:status changes))
                                                                                           (throw (ex-info (str "cannot set " (name (:status changes))) {}))
                                                                                           (update-row! wsd-id changes)))]
                              (try
                                (ws/create-workspace! {:name         "Status write failed"
                                                       :creator_id   (mt/user->id :crowberto)
                                                       :database_ids [db1-id db2-id db3-id]})
                                nil
                                (catch ExceptionInfo e e)))
                ws-id       (t2/select-one-pk :model/Workspace :name "Status write failed")]
            (try
              (is (=? {:status-code 500 :cleanup_required true :workspace_id ws-id
                       :message     #"^boom; lock timed out; app db down$"}
                      (ex-data e))
                  "the create still answers the 500 that asks for a delete")
              (let [[^Throwable cleanup-e]  (.getSuppressed ^Throwable e)
                    ^Throwable lock-e       (ex-cause cleanup-e)
                    [^Throwable delete-e]   (.getSuppressed cleanup-e)]
                (is (= "lock timed out" (ex-message lock-e)))
                (is (= ["cannot set teardown_failed"] (map ex-message (.getSuppressed lock-e))))
                (is (= "app db down" (ex-message delete-e)))
                (is (= ["cannot set never_started"] (map ex-message (.getSuppressed delete-e)))))
              (is (= {db1-id :provisioned, db3-id :provisioning}
                     (into {} (map (juxt :database_id :status)) (t2/select :model/WorkspaceDatabase :workspace_id ws-id)))
                  "each row keeps the status it had, and the second database's row is gone")
              (finally
                (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)))))))))

(defn- workspace-database-statuses [ws-id]
  (t2/select-fn->fn :database_id :status :model/WorkspaceDatabase :workspace_id ws-id))

(deftest add-workspace-database-cleanup-cannot-set-a-status-test
  ;; Committed `with-temp`: the bookkeeping writes on a fresh autocommit connection.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (testing (str "when an add's provisioning fails, its teardown fails before the destroy and the row cannot be "
                      "set :teardown_failed, the row keeps its status and the write's error is attached as suppressed")
          (let [ws-id       (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                              (:id (ws/create-workspace! {:name         "Add cleanup failed"
                                                          :creator_id   (mt/user->id :crowberto)
                                                          :database_ids [db1-id]})))
                update-row! ws.db/update-workspace-database!
                e           (with-redefs [provisioning/dispatching-provisioner          (recording-provisioner-failing-init db2-id (atom #{}) #{})
                                          ;; the provisioning takes the first lock, the teardown the second
                                          provisioning/do-with-workspace-database-lock (lock-that-fails-once db2-id 2)
                                          ws.db/update-workspace-database!             (fn [wsd-id changes]
                                                                                         (if (= :teardown_failed (:status changes))
                                                                                           (throw (ex-info "cannot set teardown_failed" {}))
                                                                                           (update-row! wsd-id changes)))]
                              (try
                                (ws/add-workspace-database! ws-id db2-id)
                                nil
                                (catch ExceptionInfo e e)))]
            (try
              (is (=? {:status-code 500 :cleanup_required true :message "boom; lock timed out"}
                      (ex-data e)))
              (is (= "boom" (ex-message (ex-cause e))))
              (let [[^Throwable lock-e :as suppressed] (.getSuppressed ^Throwable e)]
                (is (= ["lock timed out"] (map ex-message suppressed)))
                (is (= ["cannot set teardown_failed"] (map ex-message (.getSuppressed lock-e)))))
              (is (= {db1-id :provisioned, db2-id :unprovisioned} (workspace-database-statuses ws-id))
                  "the new row keeps the status its failed provisioning set, and the other row is untouched")
              (finally
                (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)))))))))

(deftest remove-workspace-database-cannot-set-the-status-back-test
  ;; Committed `with-temp`: the bookkeeping writes on a fresh autocommit connection.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (testing (str "when a remove's teardown fails before the warehouse call and the status cannot be set back, the "
                      "row stays :deprovisioning and the error is attached as suppressed")
          (let [ws-id       (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                              (:id (ws/create-workspace! {:name         "Remove restore failed"
                                                          :creator_id   (mt/user->id :crowberto)
                                                          :database_ids [db1-id db2-id]})))
                transition! ws.db/transition-workspace-database-at!
                e           (with-redefs [provisioning/dispatching-provisioner          (stub-provisioner)
                                          provisioning/do-with-workspace-database-lock (lock-that-fails-once db2-id 1)
                                          ws.db/transition-workspace-database-at!      (fn [id from to updated-at]
                                                                                         (if (= :deprovisioning to)
                                                                                           (transition! id from to updated-at)
                                                                                           (throw (ex-info "app db down" {}))))]
                              (try
                                (ws/remove-workspace-database! ws-id db2-id)
                                nil
                                (catch ExceptionInfo e e)))]
            (try
              (is (=? {:status-code 500 :message "lock timed out"} (ex-data e)))
              (is (= "lock timed out" (ex-message (ex-cause e))))
              (is (= ["app db down"] (map ex-message (.getSuppressed ^Throwable (ex-cause e)))))
              (is (= {db1-id :provisioned, db2-id :deprovisioning} (workspace-database-statuses ws-id)))
              (finally
                (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)))))))))

(deftest delete-skips-the-warehouse-teardown-of-a-never-started-row-test
  ;; Committed `with-temp`: the bookkeeping writes on a fresh autocommit connection.
  (mt/test-helpers-set-global-values!
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}
                   :model/Database {db3-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db3-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        ;; The first database is provisioned. The second one's init fails, and its teardown fails before the destroy:
        ;; the first lock of its row is its provisioning, the second is its teardown. The third never starts, and
        ;; the delete of its row fails.
        (let [delete-row! ws.db/delete-workspace-database!
              e           (with-redefs [provisioning/dispatching-provisioner          (recording-provisioner-failing-init db2-id (atom #{}) #{})
                                        provisioning/do-with-workspace-database-lock (lock-that-fails-once db2-id 2)
                                        ws.db/delete-workspace-database!             (fn [wsd-id]
                                                                                       (if (= db3-id (t2/select-one-fn :database_id :model/WorkspaceDatabase :id wsd-id))
                                                                                         (throw (ex-info "app db down" {}))
                                                                                         (delete-row! wsd-id)))]
                            (try
                              (ws/create-workspace! {:name         "Never started"
                                                     :creator_id   (mt/user->id :crowberto)
                                                     :database_ids [db1-id db2-id db3-id]})
                              nil
                              (catch ExceptionInfo e e)))
              ws-id       (t2/select-one-pk :model/Workspace :name "Never started")
              detailed    (atom #{})
              destroyed   (atom #{})
              recording   (reify provisioning/Provisioner
                            (details  [_ _ db _]  (swap! detailed conj (:id db))
                              {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   nil)
                            (grant!   [_ _ _ _ _] nil)
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ db _]  (swap! destroyed conj (:id db))))]
          (is (=? {:status-code 500 :cleanup_required true} (ex-data e)))
          (is (= {db2-id :teardown_failed, db3-id :never_started}
                 (into {} (map (juxt :database_id :status)) (t2/select :model/WorkspaceDatabase :workspace_id ws-id)))
              "only the row whose provisioning never started carries the marker")
          (with-redefs [provisioning/dispatching-provisioner recording]
            (is (nil? (ws/delete-workspace! ws-id))))
          (is (nil? (ws/get-workspace ws-id)))
          (is (not (t2/exists? :model/WorkspaceDatabase :workspace_id ws-id)))
          (is (= #{db2-id} @destroyed)
              "the delete tears down the database whose init ran and failed, and not the never-started one")
          (is (= #{db2-id} @detailed)
              "the delete computes no warehouse names for the never-started database"))))))

(deftest create-workspace-empty-input-schemas-test
  (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
    (testing "a database with schemas but no synced tables is rejected before anything is created"
      (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                  :details  {}
                                                  :settings {:database-enable-workspaces true}}]
        (mt/with-model-cleanup [:model/Workspace]
          (is (=? {:message #".*no synced schemas.*"
                   :data    {:status-code 400 :database_id db-id}}
                  (try
                    (ws/create-workspace! {:name         "No Inputs"
                                           :creator_id   (mt/user->id :crowberto)
                                           :database_ids [db-id]})
                    nil
                    (catch ExceptionInfo e {:message (ex-message e) :data (ex-data e)}))))
          (is (not (t2/exists? :model/Workspace :name "No Inputs"))))))))

(deftest create-workspace-refuses-mysql-test
  (testing "a MySQL database is rejected before anything is created, even with database-enable-workspaces stored"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      ;; a raw update: the model refuses the setting on MySQL
      (t2/update! (t2/table-name :model/Database) :toucan/pk db-id {:engine "mysql"})
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (is (=? {:message "Workspaces are not enabled for this database"
                   :data    {:status-code 400 :database_id db-id}}
                  (try
                    (ws/create-workspace! {:name         "MySQL"
                                           :creator_id   (mt/user->id :crowberto)
                                           :database_ids [db-id]})
                    nil
                    (catch ExceptionInfo e {:message (ex-message e) :data (ex-data e)}))))
          (is (not (t2/exists? :model/Workspace :name "MySQL"))))))))

(deftest refused-init-row-is-never-torn-down-by-a-concurrent-delete-test
  (testing "a DELETE that runs once a refused init has released the per-row lock destroys nothing"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [destroyed   (atom 0)
              refusing    (reify provisioning/Provisioner
                            (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   (throw (ex-info "user exists" {:status-code        409
                                                                                 :workspace/cleanup? false})))
                            (grant!   [_ _ _ _ _] nil)
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ _ _]   (swap! destroyed inc)))
              lock!       provisioning/do-with-workspace-database-lock
              injected?   (atom false)
              deleted     (promise)]
          (with-redefs [provisioning/dispatching-provisioner           refusing
                        provisioning/do-with-workspace-database-lock (fn [wsd-id thunk]
                                                                       (try
                                                                         (lock! wsd-id thunk)
                                                                         (finally
                                                                           (when (compare-and-set! injected? false true)
                                                                             (let [ws-id (t2/select-one-pk :model/Workspace :name "Refused race")]
                                                                               (deliver deleted
                                                                                        (deref (future
                                                                                                 (try
                                                                                                   (ws/delete-workspace! ws-id)
                                                                                                   :deleted
                                                                                                   (catch Throwable t t)))
                                                                                               90000
                                                                                               :timeout)))))))]
            (is (thrown-with-msg? ExceptionInfo #"user exists"
                                  (ws/create-workspace! {:name         "Refused race"
                                                         :creator_id   (mt/user->id :crowberto)
                                                         :database_ids [db-id]}))))
          (is (= :deleted (deref deleted 0 :not-run))
              "the DELETE ran to completion after the lock was released")
          (is (zero? @destroyed)
              "destroy would drop the user init refused, which may belong to another parent"))))))

(deftest create-workspace-failure-never-destroys-a-database-whose-init-never-ran-test
  (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                               :details  {}
                                               :settings {:database-enable-workspaces true}}
                 :model/Table _ {:db_id db1-id :schema "public" :active true}
                 :model/Database {db2-id :id} {:engine   :postgres
                                               :details  {}
                                               :settings {:database-enable-workspaces true}}
                 :model/Table _ {:db_id db2-id :schema "public" :active true}]
    (mt/with-model-cleanup [:model/Workspace]
      (letfn [(refusing [refused-db-id inited destroyed]
                (reify provisioning/Provisioner
                  (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                  (init!    [_ _ db _]
                    (swap! inited conj (:id db))
                    (when (= refused-db-id (:id db))
                      (throw (ex-info "user exists" {:status-code 409 :workspace/cleanup? false}))))
                  (grant!   [_ _ _ _ _] nil)
                  (revoke! [_ _ _ _ _] nil)
                  (destroy! [_ _ db _]  (swap! destroyed conj (:id db)))))
              (create! [ws-name provisioner]
                (with-redefs [provisioning/dispatching-provisioner provisioner]
                  (try
                    (ws/create-workspace! {:name         ws-name
                                           :creator_id   (mt/user->id :crowberto)
                                           :database_ids [db1-id db2-id]})
                    nil
                    (catch ExceptionInfo e (ex-data e)))))]
        (testing "the second database refuses after the first one's init ran: the first is destroyed"
          (let [inited    (atom #{})
                destroyed (atom #{})]
            (is (=? {:status-code 409 :cleanup_required false}
                    (create! "Second refused" (refusing db2-id inited destroyed))))
            (is (= #{db1-id db2-id} @inited))
            (is (= #{db1-id} @destroyed))))
        (testing "the first database refuses: the second one's init never ran, so nothing of it is destroyed"
          (let [inited    (atom #{})
                destroyed (atom #{})]
            (is (=? {:status-code 409 :cleanup_required false}
                    (create! "First refused" (refusing db1-id inited destroyed))))
            (is (= #{db1-id} @inited)
                "only the first database's init ran")
            (is (= #{} @destroyed)
                "destroy drops the role and schema of the computed names, which another parent may own")
            (is (not (t2/exists? :model/Workspace :name "First refused")))
            (is (not (t2/exists? :model/WorkspaceDatabase :database_id [:in [db1-id db2-id]])))))))))

(defn- add-database!
  "Test helper: insert a WorkspaceDatabase row for `workspace-id` and provision it
   (blocking). Replaces the removed production add-database! for test setup."
  [workspace-id database-id input-schemas]
  (t2/with-transaction [_conn]
    (let [wsd-id (t2/insert-returning-pk! :model/WorkspaceDatabase
                                          {:workspace_id     workspace-id
                                           :database_id      database-id
                                           :input_schemas    input-schemas
                                           :database_details {}
                                           :output_namespace ""})]
      (provisioning/provision-single! wsd-id))))

;;; ----------------------------------------- Delete Workspace ------------------------------------------------

(deftest delete-workspace-test
  (testing "delete deprovisions all databases first"
    (mt/with-model-cleanup [:model/Workspace]
      (let [ws (ws/create-workspace! {:name "Delete WS" :creator_id (mt/user->id :crowberto)})]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (add-database! (:id ws) (mt/id) ["PUBLIC"]))
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (ws/delete-workspace! (:id ws)))
        (is (nil? (ws/get-workspace (:id ws)))))))
  (testing "delete workspace with no databases"
    (mt/with-model-cleanup [:model/Workspace]
      (let [ws (ws/create-workspace! {:name "Empty WS" :creator_id (mt/user->id :crowberto)})]
        (is (nil? (ws/delete-workspace! (:id ws))))
        (is (nil? (ws/get-workspace (:id ws))))))))

(deftest delete-workspace-with-pending-status-test
  (testing "a stale :provisioning/:deprovisioning row (left by a crashed instance) is torn down like any other state"
    (doseq [pending-status [:provisioning :deprovisioning]]
      (testing (str "status " pending-status)
        (mt/with-model-cleanup [:model/Workspace]
          (let [ws     (ws/create-workspace! {:name       (str "Pending " (name pending-status))
                                              :creator_id (mt/user->id :crowberto)})
                _      (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                         (add-database! (:id ws) (mt/id) ["PUBLIC"]))
                wsd-id (t2/select-one-pk :model/WorkspaceDatabase :workspace_id (:id ws))]
            ;; force the row into a pending state last touched long ago, as a crash
            ;; leaves it. :provisioning rows that crashed never stored their iso
            ;; details, so clear them too.
            (t2/update! :model/WorkspaceDatabase {:id wsd-id}
                        (cond-> {:status     pending-status
                                 :updated_at (t/minus (t/offset-date-time) (t/hours 1))}
                          (= pending-status :provisioning)
                          (assoc :output_namespace "" :database_details {})))
            (let [destroyed? (atom false)
                  recording  (reify provisioning/Provisioner
                               (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                               (init!    [_ _ _ _]   nil)
                               (grant!   [_ _ _ _ _] nil)
                               (revoke! [_ _ _ _ _] nil)
                               (destroy! [_ _ _ _]   (reset! destroyed? true) nil))]
              (with-redefs [provisioning/dispatching-provisioner recording]
                (is (nil? (ws/delete-workspace! (:id ws)))))
              (is (true? @destroyed?)
                  "pending rows get a real warehouse teardown, not an app-DB-only removal")
              (is (nil? (ws/get-workspace (:id ws))))
              (is (not (t2/exists? :model/WorkspaceDatabase :id wsd-id))))))))))

(deftest delete-workspace-while-in-flight-test
  (testing "a fresh :provisioning/:deprovisioning row means work is running: delete refuses with 409 and touches nothing"
    (doseq [pending-status [:provisioning :deprovisioning]]
      (testing (str "status " pending-status)
        (mt/with-model-cleanup [:model/Workspace]
          (let [ws         (ws/create-workspace! {:name       (str "Busy " (name pending-status))
                                                  :creator_id (mt/user->id :crowberto)})
                _          (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                             (add-database! (:id ws) (mt/id) ["PUBLIC"]))
                wsd-id     (t2/select-one-pk :model/WorkspaceDatabase :workspace_id (:id ws))
                _          (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:status pending-status})
                destroyed? (atom false)
                recording  (reify provisioning/Provisioner
                             (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                             (init!    [_ _ _ _]   nil)
                             (grant!   [_ _ _ _ _] nil)
                             (revoke! [_ _ _ _ _] nil)
                             (destroy! [_ _ _ _]   (reset! destroyed? true) nil))
                e          (with-redefs [provisioning/dispatching-provisioner recording]
                             (try
                               (ws/delete-workspace! (:id ws))
                               nil
                               (catch ExceptionInfo e e)))]
            (is (=? {:status-code 409 :error-code "workspace_busy"}
                    (ex-data e)))
            (is (false? @destroyed?)
                "no teardown runs while the other operation holds the row")
            (is (=? {:status pending-status}
                    (t2/select-one :model/WorkspaceDatabase :id wsd-id)))
            (is (some? (ws/get-workspace (:id ws))))
            (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:status :provisioned})
            (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
              (is (nil? (ws/delete-workspace! (:id ws)))))))))))

;;; ------------------------------------------- A running delete ------------------------------------------------

(defn- counting-provisioner
  "A provisioner that counts its destroys in the atom `destroys`."
  [destroys]
  (reify provisioning/Provisioner
    (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
    (init!    [_ _ _ _]   nil)
    (grant!   [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ _ _]   (swap! destroys inc))))

(deftest delete-workspace-marks-its-databases-deprovisioning-test
  (testing "a DELETE whose lock times out, before any warehouse call"
    (doseq [[previous-status changes] [[:provisioned {}]
                                       ;; left by a crashed instance an hour ago, so it is not busy
                                       [:provisioning {:status     :provisioning
                                                       :updated_at (t/minus (t/offset-date-time) (t/hours 1))}]]]
      (testing (str "on a " previous-status " row")
        (mt/with-model-cleanup [:model/Workspace]
          (let [ws       (ws/create-workspace! {:name       (str "Lock lost " (name previous-status))
                                                :creator_id (mt/user->id :crowberto)})
                _        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                           (add-database! (:id ws) (mt/id) ["PUBLIC"]))
                wsd-id   (t2/select-one-pk :model/WorkspaceDatabase :workspace_id (:id ws))
                _        (when (seq changes)
                           (t2/update! :model/WorkspaceDatabase {:id wsd-id} changes))
                before   (t2/select-one :model/WorkspaceDatabase :id wsd-id)
                at-lock  (atom nil)
                destroys (atom 0)]
            (with-redefs [provisioning/dispatching-provisioner          (counting-provisioner destroys)
                          provisioning/do-with-workspace-database-lock (fn [wsd-id _thunk]
                                                                         (reset! at-lock (t2/select-one-fn :status :model/WorkspaceDatabase :id wsd-id))
                                                                         (throw (ex-info "lock timed out" {})))]
              (is (thrown-with-msg? ExceptionInfo #"lock timed out"
                                    (ws/delete-workspace! (:id ws)))))
            (is (= :deprovisioning @at-lock)
                "the DELETE marks the row before it takes the lock, so the busy check refuses other requests")
            (is (zero? @destroys))
            (is (= (select-keys before [:status :updated_at :output_namespace :database_details])
                   (select-keys (t2/select-one :model/WorkspaceDatabase :id wsd-id)
                                [:status :updated_at :output_namespace :database_details]))
                "the row is as it was: a :teardown_failed row could be abandoned with ?force=true, and its warehouse objects are intact")
            (testing "a retried DELETE is not refused as busy, and tears the database down"
              (with-redefs [provisioning/dispatching-provisioner (counting-provisioner destroys)]
                (is (nil? (ws/delete-workspace! (:id ws)))))
              (is (= 1 @destroys))
              (is (nil? (ws/get-workspace (:id ws)))))))))))

(deftest delete-workspace-cannot-set-the-status-back-test
  (testing "when the status cannot be set back, the row stays :deprovisioning and the error is attached as suppressed"
    (mt/with-model-cleanup [:model/Workspace]
      (let [ws          (ws/create-workspace! {:name "Restore failed" :creator_id (mt/user->id :crowberto)})
            _           (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                          (add-database! (:id ws) (mt/id) ["PUBLIC"]))
            wsd-id      (t2/select-one-pk :model/WorkspaceDatabase :workspace_id (:id ws))
            transition! ws.db/transition-workspace-database-at!
            e           (with-redefs [provisioning/dispatching-provisioner          (stub-provisioner)
                                      provisioning/do-with-workspace-database-lock (fn [_wsd-id _thunk]
                                                                                     (throw (ex-info "lock timed out" {})))
                                      ws.db/transition-workspace-database-at!      (fn [id from to updated-at]
                                                                                     (if (= :deprovisioning to)
                                                                                       (transition! id from to updated-at)
                                                                                       (throw (ex-info "app db down" {}))))]
                          (try
                            (ws/delete-workspace! (:id ws))
                            nil
                            (catch ExceptionInfo e e)))]
        (is (= "lock timed out" (ex-message e)))
        (is (= ["app db down"] (map ex-message (.getSuppressed ^Throwable (ex-cause e)))))
        (is (=? {:status :deprovisioning} (t2/select-one :model/WorkspaceDatabase :id wsd-id)))
        (is (=? {:status-code 409 :error-code "workspace_busy"}
                (try
                  (ws/delete-workspace! (:id ws))
                  nil
                  (catch ExceptionInfo e (ex-data e))))
            "a retried DELETE is refused as busy until the row is 15 minutes old")
        (t2/update! :model/WorkspaceDatabase {:id wsd-id} {:updated_at (t/minus (t/offset-date-time) (t/hours 1))})
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (is (nil? (ws/delete-workspace! (:id ws)))))))))

(deftest delete-workspace-loses-a-row-to-another-request-test
  (testing "a DELETE that loses a row to another request answers 409 and sets back the rows it marked"
    (mt/with-temp [:model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [ws          (ws/create-workspace! {:name "Lost the race" :creator_id (mt/user->id :crowberto)})
              _           (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                            (add-database! (:id ws) (mt/id) ["PUBLIC"])
                            (add-database! (:id ws) db2-id ["public"]))
              before      (t2/select-fn-set (juxt :id :status :updated_at) :model/WorkspaceDatabase :workspace_id (:id ws))
              transition! ws.db/transition-workspace-database-at!
              marks       (atom 0)
              destroys    (atom 0)
              e           (with-redefs [provisioning/dispatching-provisioner    (counting-provisioner destroys)
                                        ;; the second row's status changed after this DELETE read it
                                        ws.db/transition-workspace-database-at! (fn [id from to updated-at]
                                                                                  (if (and (= :deprovisioning to) (= 2 (swap! marks inc)))
                                                                                    0
                                                                                    (transition! id from to updated-at)))]
                            (try
                              (ws/delete-workspace! (:id ws))
                              nil
                              (catch ExceptionInfo e e)))]
          (is (=? {:status-code 409 :error-code "workspace_busy"} (ex-data e)))
          (is (zero? @destroys))
          (is (= before
                 (t2/select-fn-set (juxt :id :status :updated_at) :model/WorkspaceDatabase :workspace_id (:id ws)))
              "nothing changed")
          (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
            (is (nil? (ws/delete-workspace! (:id ws))))))))))

(deftest delete-workspace-loses-a-row-and-cannot-set-one-back-test
  (testing "when one marked row cannot be set back, the others still are, and the DELETE answers 409"
    (mt/with-temp [:model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Database {db3-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [ws          (ws/create-workspace! {:name "Lost the race" :creator_id (mt/user->id :crowberto)})
              _           (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                            (add-database! (:id ws) (mt/id) ["PUBLIC"])
                            (add-database! (:id ws) db2-id ["public"])
                            (add-database! (:id ws) db3-id ["public"]))
              rows        #(t2/select-fn->fn :id (juxt :status :updated_at) :model/WorkspaceDatabase
                                             :workspace_id (:id ws))
              before      (rows)
              transition! ws.db/transition-workspace-database-at!
              marked      (atom [])
              ;; marks two rows, finds the third changed by another request, and cannot set the first one back
              transition  (fn [id from to updated-at]
                            (cond
                              (and (= :deprovisioning to) (= 2 (count @marked))) 0
                              (= :deprovisioning to)                             (do (swap! marked conj id)
                                                                                     (transition! id from to updated-at))
                              (= id (first @marked))                             (throw (ex-info "app db down" {}))
                              :else                                              (transition! id from to updated-at)))
              e           (with-redefs [provisioning/dispatching-provisioner    (stub-provisioner)
                                        ws.db/transition-workspace-database-at! transition]
                            (try
                              (ws/delete-workspace! (:id ws))
                              nil
                              (catch ExceptionInfo e e)))
              after       (rows)
              [failed restored] @marked]
          (is (=? {:status-code 409 :error-code "workspace_busy"} (ex-data e)))
          (is (re-find #"could not be set back" (ex-message e)))
          (is (= ["app db down"] (map ex-message (.getSuppressed ^Throwable e))))
          (is (= :deprovisioning (first (after failed))))
          (is (= (before restored) (after restored)))
          (is (= (dissoc before failed restored) (dissoc after failed restored))
              "the row lost to the other request is untouched"))))))

;;; ------------------------------------- Delete during a running create ----------------------------------------

(defn- do-with-committed-databases!
  "Call `f` with the ids of two committed Databases eligible for workspaces, each with one synced Table. Afterwards,
  delete any Workspace created meanwhile, the Databases and their WorkspaceDatabase rows. Not `mt/with-temp`: a
  thread started inside it shares the test's app-DB connection, so the per-row locks of a create and a delete on two
  threads would not exclude each other."
  [f]
  (let [db-ids (vec (for [_ (range 2)]
                      (let [db-id (t2/insert-returning-pk! :model/Database {:name     (mt/random-name)
                                                                            :engine   :postgres
                                                                            :details  {}
                                                                            :settings {:database-enable-workspaces true}})]
                        (t2/insert! :model/Table {:db_id db-id :schema "public" :name "t" :active true})
                        db-id)))]
    (try
      (mt/with-model-cleanup [:model/Workspace]
        (apply f db-ids))
      (finally
        (t2/delete! :model/WorkspaceDatabase :database_id [:in db-ids])
        (t2/delete! :model/Database :id [:in db-ids])))))

(defn- recording-provisioner
  "A provisioner that adds the id of each Database it inits to the set in `inited`, and of each Database it destroys
  to the set in `destroyed`. When given, `init!` is called with the Database after it is recorded."
  [inited destroyed & {:keys [init!]}]
  (reify provisioning/Provisioner
    (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
    (init!    [_ _ db _]  (swap! inited conj (:id db)) (when init! (init! db)))
    (grant!   [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ db _]  (swap! destroyed conj (:id db)))))

(defn- gated-provision-workspace-database!
  "A replacement for `provisioning/provision-workspace-database!`. Its first call delivers the row's id to `at-gate`
  and waits for `release`: `:before` the row's warehouse work starts, or `:after` the row is provisioned."
  [where at-gate release]
  (let [provision! provisioning/provision-workspace-database!
        calls      (atom 0)
        gate!      (fn [wsd-id]
                     (deliver at-gate wsd-id)
                     (deref release 30000 nil))]
    (fn [wsd-id provisioner]
      (let [first? (= 1 (swap! calls inc))]
        (when (and first? (= where :before))
          (gate! wsd-id))
        (let [result (provision! wsd-id provisioner)]
          (when (and first? (= where :after))
            (gate! wsd-id))
          result)))))

(deftest delete-before-a-database-starts-provisioning-answers-busy-test
  (doseq [[gate where expected-statuses] [["before the first database's provisioning starts" :before [:provisioning :provisioning]]
                                          ["after the first database is provisioned, before the second's starts" :after [:provisioned :provisioning]]]]
    (testing (str "a DELETE " gate)
      (do-with-committed-databases!
       (fn [db1-id db2-id]
         (let [ws-name   (str "Gated delete " (name where))
               inited    (atom #{})
               destroyed (atom #{})
               at-gate   (promise)
               release   (promise)]
           (try
             (is (nil? t2.connection/*current-connectable*)
                 "premise: no app-DB connection is bound, so each thread uses its own")
             (with-redefs [provisioning/dispatching-provisioner         (recording-provisioner inited destroyed)
                           provisioning/provision-workspace-database! (gated-provision-workspace-database! where at-gate release)]
               (let [create  (future (try
                                       (ws/create-workspace! {:name         ws-name
                                                              :creator_id   (mt/user->id :crowberto)
                                                              :database_ids [db1-id db2-id]})
                                       (catch ExceptionInfo e e)))
                     _       (is (not= ::timeout (deref at-gate 20000 ::timeout))
                                 "premise: the create reached the gate")
                     ws-id   (t2/select-one-pk :model/Workspace :name ws-name)
                     _       (is (= expected-statuses
                                    (t2/select-fn-vec :status :model/WorkspaceDatabase :workspace_id ws-id
                                                      {:order-by [:id]}))
                                 "every database the create has not finished is :provisioning, so the busy check sees it")
                     delete  (try
                               (ws/delete-workspace! ws-id)
                               :deleted
                               (catch ExceptionInfo e (ex-data e)))
                     _       (deliver release true)
                     created (deref create 30000 ::timeout)]
                 (is (=? {:status-code 409 :error-code "workspace_busy"} delete))
                 (is (= #{} (reduce disj @destroyed @inited))
                     "a teardown drops the user and schema of the computed names, which another parent may own")
                 (is (=? {:databases [{:status :provisioned} {:status :provisioned}]}
                         created)
                     "the refused DELETE left the create alone")))
             (finally
               (deliver release true)))))))))

(deftest delete-during-a-live-create-answers-busy-and-destroys-nothing-test
  (testing "a DELETE while the first database's init runs answers 409 workspace_busy, and destroys nothing of that database after init refuses"
    (do-with-committed-databases!
     (fn [db1-id db2-id]
       (let [inited    (atom #{})
             destroyed (atom #{})
             in-init   (promise)
             release   (promise)
             refusing  (recording-provisioner inited destroyed
                                              :init! (fn [db]
                                                       (when (= db1-id (:id db))
                                                         (deliver in-init true)
                                                         (deref release 20000 nil)
                                                         (throw (ex-info "user exists" {:status-code        409
                                                                                        :workspace/cleanup? false})))))]
         (try
           (is (nil? t2.connection/*current-connectable*)
               "premise: no app-DB connection is bound, so each thread uses its own")
           (with-redefs [provisioning/dispatching-provisioner refusing]
             (let [create (future (try
                                    (ws/create-workspace! {:name         "Refused during delete"
                                                           :creator_id   (mt/user->id :crowberto)
                                                           :database_ids [db1-id db2-id]})
                                    (catch ExceptionInfo e e)))
                   _      (is (true? (deref in-init 20000 false))
                              "premise: the create is in the first database's init")
                   ws-id  (t2/select-one-pk :model/Workspace :name "Refused during delete")
                   delete (future (try
                                    (ws/delete-workspace! ws-id)
                                    :deleted
                                    (catch ExceptionInfo e (ex-data e))))
                   early  (deref delete 5000 ::still-waiting)]
               (deliver release true)
               (is (=? {:status-code 409 :error-code "workspace_busy"} early)
                   "the DELETE answers at once, without waiting for the create's per-row lock")
               (is (=? {:status-code 409 :error-code "workspace_busy"} (deref delete 90000 ::timeout)))
               (let [created (deref create 90000 ::timeout)]
                 (is (re-find #"user exists" (str (ex-message created)))
                     "the create answers init's refusal")
                 (is (=? {:status-code 409 :cleanup_required false} (ex-data created))
                     "the create keeps the refusal's own status"))))
           (is (= #{db1-id} @inited)
               "premise: only the first database's init ran")
           (is (= #{} @destroyed)
               "a teardown drops a user and schema of the computed names, which another parent may own")
           (is (not (t2/exists? :model/Workspace :name "Refused during delete")))
           (finally
             (deliver release true))))))))

(deftest delete-workspace-teardown-failure-test
  (testing "when teardown fails, nothing is deleted: the row and the workspace are kept for retry"
    (mt/with-model-cleanup [:model/Workspace]
      (let [ws     (ws/create-workspace! {:name "Unreachable WS" :creator_id (mt/user->id :crowberto)})
            _      (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                     (add-database! (:id ws) (mt/id) ["PUBLIC"]))
            wsd-id (t2/select-one-pk :model/WorkspaceDatabase :workspace_id (:id ws))
            boom   (reify provisioning/Provisioner
                     (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                     (init!    [_ _ _ _]   nil)
                     (grant!   [_ _ _ _ _] nil)
                     (revoke! [_ _ _ _ _] nil)
                     (destroy! [_ _ _ _]   (throw (ex-info "Connection refused" {}))))]
        (with-redefs [provisioning/dispatching-provisioner boom]
          (is (thrown-with-msg? ExceptionInfo #"Connection refused"
                                (ws/delete-workspace! (:id ws)))
              "the combined teardown failure is thrown, carrying what the database returned"))
        (is (some? (ws/get-workspace (:id ws)))
            "the workspace must be kept when any teardown fails")
        (is (=? {:status           :teardown_failed
                 :output_namespace "mb_iso_stub"}
                (t2/select-one :model/WorkspaceDatabase :id wsd-id))
            "the failed row is kept as :teardown_failed, with the identifiers of what may remain")
        (is (thrown-with-msg? ExceptionInfo #"active workspace_database rows.*force=true"
                              (workspace-database/delete-workspace-databases-of-databases! [(mt/id)]))
            "a :teardown_failed row blocks deleting its Database, so the record of leftovers survives")
        (testing "retrying the delete once the warehouse is reachable finishes the job"
          (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
            (is (nil? (ws/delete-workspace! (:id ws)))))
          (is (nil? (ws/get-workspace (:id ws))))
          (is (not (t2/exists? :model/WorkspaceDatabase :id wsd-id))))))))

(deftest delete-workspace-combines-teardown-failures-test
  (testing "every database gets its teardown attempt and all failures come back as one combined exception"
    (mt/with-temp [:model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [ws   (ws/create-workspace! {:name "Multi fail" :creator_id (mt/user->id :crowberto)})
              _    (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                     (add-database! (:id ws) (mt/id) ["PUBLIC"])
                     (add-database! (:id ws) db2-id ["public"]))
              boom (reify provisioning/Provisioner
                     (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                     (init!    [_ _ _ _]   nil)
                     (grant!   [_ _ _ _ _] nil)
                     (revoke! [_ _ _ _ _] nil)
                     (destroy! [_ _ db _]  (throw (ex-info (str "down: " (:id db)) {}))))
              e    (with-redefs [provisioning/dispatching-provisioner boom]
                     (try
                       (ws/delete-workspace! (:id ws))
                       nil
                       (catch Throwable t t)))]
          (is (some? e))
          (is (= #{(str "down: " (mt/id)) (str "down: " db2-id)}
                 (set (str/split (ex-message e) #"; ")))
              "the message joins what each database returned")
          (is (some? (ex-cause e))
              "the first failure is the cause")
          (is (= 1 (count (.getSuppressed ^Throwable e)))
              "the remaining failures are suppressed")
          (is (= 2 (t2/count :model/WorkspaceDatabase :workspace_id (:id ws)))
              "both rows are kept for retry")
          (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
            (is (nil? (ws/delete-workspace! (:id ws))))))))))

(deftest workspace-mode-settings-are-unknown-test
  (doseq [setting-name ["workspaces-enabled" "instance-workspace"]]
    (testing setting-name
      (is (= (format "Unknown setting: :%s" setting-name)
             (:message (mt/user-http-request :crowberto :put 500 (str "setting/" setting-name) {:value true})))))))

(deftest delete-during-a-create-longer-than-the-busy-window-test
  (doseq [[aged expected] [["only the unfinished database's row is older than the busy window" :busy]
                           ["every row of the workspace is older than the busy window" :deleted]]]
    (testing (str "a DELETE after the first database is provisioned, before the second's starts, when " aged)
      (do-with-committed-databases!
       (fn [db1-id db2-id]
         (let [ws-name   (str "Long create " (name expected))
               inited    (atom #{})
               destroyed (atom #{})
               at-gate   (promise)
               release   (promise)]
           (try
             (is (nil? t2.connection/*current-connectable*)
                 "premise: no app-DB connection is bound, so each thread uses its own")
             (with-redefs [provisioning/dispatching-provisioner       (recording-provisioner inited destroyed)
                           provisioning/provision-workspace-database! (gated-provision-workspace-database! :after at-gate release)]
               (let [create  (future (try
                                       (ws/create-workspace! {:name         ws-name
                                                              :creator_id   (mt/user->id :crowberto)
                                                              :database_ids [db1-id db2-id]})
                                       (catch Throwable e e)))
                     _       (is (not= ::timeout (deref at-gate 20000 ::timeout))
                                 "premise: the create reached the gate")
                     ws-id   (t2/select-one-pk :model/Workspace :name ws-name)
                     old     (t/minus (t/offset-date-time) (t/minutes 16))
                     ;; the create wrote the second database's row only at the insert
                     _       (t2/update! :model/WorkspaceDatabase
                                         (cond-> {:workspace_id ws-id}
                                           (= expected :busy) (assoc :status :provisioning))
                                         {:updated_at old})
                     _       (is (= [:provisioned :provisioning]
                                    (t2/select-fn-vec :status :model/WorkspaceDatabase :workspace_id ws-id
                                                      {:order-by [:id]}))
                                 "premise: the first database is provisioned, the second has not started")
                     delete  (try
                               (ws/delete-workspace! ws-id)
                               :deleted
                               (catch ExceptionInfo e (ex-data e)))
                     _       (deliver release true)
                     created (deref create 30000 ::timeout)]
                 (case expected
                   :busy
                   (do
                     (is (=? {:status-code 409 :error-code "workspace_busy"} delete)
                         "the first database's row was written within the window, so the workspace is busy")
                     (is (= #{} (reduce disj @destroyed @inited))
                         "the refused DELETE destroyed nothing of the database that has not started")
                     (is (=? {:databases [{:status :provisioned} {:status :provisioned}]}
                             created)
                         "the refused DELETE left the create alone"))

                   :deleted
                   (do
                     (is (= :deleted delete)
                         "no row was written within the window, so the create counts as crashed")
                     (is (= #{db1-id db2-id} @destroyed))
                     (is (not (t2/exists? :model/Workspace :id ws-id)))))))
             (finally
               (deliver release true)))))))))

(deftest delete-soon-after-a-slow-database-finishes-answers-busy-test
  (testing (str "app DB " (mdb/db-type) ": a DELETE 1.5 s after a 4 s first init finishes, with a 5 s busy window, "
                "answers 409 workspace_busy, because the finished row's updated_at is when its :provisioned write ran")
    (do-with-committed-databases!
     (fn [db1-id db2-id]
       (let [ws-name   "Slow first init"
             inited    (atom #{})
             destroyed (atom #{})
             init-done (atom nil)
             at-gate   (promise)
             release   (promise)
             slow      (recording-provisioner inited destroyed
                                              :init! (fn [db]
                                                       (when (= db1-id (:id db))
                                                         (Thread/sleep 4000)
                                                         (reset! init-done (t/offset-date-time)))))]
         (try
           (is (nil? t2.connection/*current-connectable*)
               "premise: no app-DB connection is bound, so each thread uses its own")
           (with-redefs [ws/in-flight-stale-after                   (t/seconds 5)
                         provisioning/dispatching-provisioner       slow
                         provisioning/provision-workspace-database! (gated-provision-workspace-database! :after at-gate release)]
             (let [create     (future (try
                                        (ws/create-workspace! {:name         ws-name
                                                               :creator_id   (mt/user->id :crowberto)
                                                               :database_ids [db1-id db2-id]})
                                        (catch Throwable e e)))
                   _          (is (not= ::timeout (deref at-gate 20000 ::timeout))
                                  "premise: the create provisioned the first database and holds before the second")
                   _          (Thread/sleep 1500)
                   ws-id      (t2/select-one-pk :model/Workspace :name ws-name)
                   updated-at (t2/select-one-fn :updated_at :model/WorkspaceDatabase
                                                :workspace_id ws-id :database_id db1-id)
                   delete     (try
                                (ws/delete-workspace! ws-id)
                                :deleted
                                (catch ExceptionInfo e (ex-data e)))
                   _          (deliver release true)
                   created    (deref create 30000 ::timeout)]
               (log/infof "app DB %s: first row's updated_at minus the end of its init: %d ms"
                          (mdb/db-type)
                          (t/as (t/duration @init-done updated-at) :millis))
               (is (not (t/before? updated-at (t/minus @init-done (t/millis 250))))
                   "the :provisioned write stamps the moment it runs, not the start of the lock's transaction")
               (is (=? {:status-code 409 :error-code "workspace_busy"} delete))
               (is (= #{} @destroyed)
                   "the refused DELETE destroyed nothing")
               (is (=? {:databases [{:status :provisioned} {:status :provisioned}]}
                       created)
                   "the refused DELETE left the create alone")))
           (finally
             (deliver release true))))))))

;;; ------------------------------------------- isolation-passwords --------------------------------------------

(deftest isolation-passwords-test
  (mt/with-temp [:model/Workspace {ws-id :id} {}
                 :model/Database  {db-1 :id}  {}
                 :model/Database  {db-2 :id}  {}
                 :model/Database  {db-3 :id}  {}
                 :model/Database  {db-4 :id}  {}]
    ;; the details as the drivers make them, so a change of their shape breaks this test
    (let [jdbc-details (:database_details (driver/workspace-isolation-details :postgres nil {:id ws-id}))
          h2-details   (:database_details (driver/workspace-isolation-details :h2 (mt/db) {:id ws-id}))
          h2-password  (second (re-find #"PASSWORD=([^;]*)" (:db h2-details)))
          bad-details  (json/encode {:user "bad" :password "unreadable-pa55" :nonce (str (random-uuid))})]
      (mt/with-temp [:model/WorkspaceDatabase _ {:workspace_id ws-id :database_id db-1 :database_details jdbc-details}
                     :model/WorkspaceDatabase _ {:workspace_id ws-id :database_id db-2 :database_details h2-details}
                     ;; BigQuery impersonates a service account, with no password
                     :model/WorkspaceDatabase _ {:workspace_id     ws-id
                                                 :database_id      db-3
                                                 :database_details {:user                        "sa@p.iam"
                                                                    :impersonate-service-account "sa@p.iam"}}
                     :model/WorkspaceDatabase {bad-id :id} {:workspace_id ws-id :database_id db-4}]
        (testing "the password of each sql-jdbc and H2 workspace user, and nothing for BigQuery"
          (is (string? h2-password))
          (is (= #{(:password jdbc-details) h2-password}
                 (set (ws/isolation-passwords)))))
        (testing "details that do not decrypt are left out, with no warning, and the other rows are read"
          (t2/update! (t2/table-name :model/WorkspaceDatabase) :id bad-id {:database_details bad-details})
          (mt/with-dynamic-fn-redefs [encryption/maybe-decrypt (fn [v & _]
                                                                 (if (= bad-details v)
                                                                   (throw (ex-info "Expected an encrypted value" {}))
                                                                   v))]
            (mt/with-log-messages-for-level [messages [metabase-enterprise.workspaces :warn]]
              (is (= #{(:password jdbc-details) h2-password}
                     (set (ws/isolation-passwords))))
              (is (empty? (messages))))))))))

;;; ------------------------------------------- Base workspace --------------------------------------------------

(defn- granting-provisioner
  "A provisioner whose output schemas and logins carry the id of the row, and that adds `[login schemas]` of each grant
  to the vector in `grants`."
  [grants]
  (reify provisioning/Provisioner
    (details  [_ _ _ ws]         {:schema (str "out_" (:id ws)) :database_details {:user (str "login_" (:id ws))}})
    (init!    [_ _ _ _]          nil)
    (grant!   [_ _ _ ws schemas] (swap! grants conj [(-> ws :database_details :user) schemas]) nil)
    (revoke!  [_ _ _ _ _]        nil)
    (destroy! [_ _ _ _]          nil)))

(defn- wsd-id
  "The id of the row of `ws` for the Database with `database-id`."
  [ws database-id]
  (t2/select-one-pk :model/WorkspaceDatabase :workspace_id (:id ws) :database_id database-id))

(defn- do-with-eligible-databases!
  "Call `f` with the ids of two Databases eligible for workspaces and the atom of a [[granting-provisioner]]."
  [f]
  (let [database {:engine :postgres :details {} :settings {:database-enable-workspaces true}}
        grants   (atom [])]
    (mt/with-temp [:model/Database {db-1 :id} database
                   :model/Database {db-2 :id} database
                   :model/Table    _          {:db_id db-1 :schema "public" :active true}
                   :model/Table    _          {:db_id db-2 :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (try
          (with-redefs [provisioning/dispatching-provisioner (granting-provisioner grants)]
            (f db-1 db-2 grants))
          (finally
            ;; MySQL refuses the one DELETE of the cleanup while one of its rows builds on another
            (t2/update! :model/Workspace {:base_workspace_id [:not= nil]} {:base_workspace_id nil})))))))

(defn- create!
  "Create a workspace of `user` on `database-ids` that builds on `base`, if any."
  ([user database-ids]
   (create! user database-ids nil))
  ([user database-ids base]
   (ws/create-workspace! {:name              (mt/random-name)
                          :creator_id        (mt/user->id user)
                          :database_ids      database-ids
                          :base_workspace_id (:id base)})))

(deftest base-workspace-test
  (do-with-eligible-databases!
   (fn [db-1 db-2 grants]
     (let [base    (create! :crowberto [db-1 db-2])
           _       (reset! grants [])
           ws      (create! :crowberto [db-1] base)
           login   #(str "login_" (wsd-id %1 %2))
           schema  #(str "out_" (wsd-id %1 %2))
           between (fn [a b db]
                     #{[(login a db) [(schema b db)]] [(login b db) [(schema a db)]]})
           new-grants (fn [thunk]
                        (reset! grants [])
                        (thunk)
                        (set @grants))]
       (testing "the logins of the two get read access on each other's output schema"
         (is (= (:id base) (:base_workspace_id ws)))
         (is (= (conj (between ws base db-1) [(login ws db-1) ["public"]])
                (set @grants))))
       (testing "also for a database that is added later"
         (let [granted (new-grants #(ws/add-workspace-database! (:id ws) db-2))]
           (is (= (conj (between ws base db-2) [(login ws db-2) ["public"]])
                  granted))))
       (testing "a database that the base loses and gets again: its new login and schema, with every workspace on it"
         (let [other   (create! :crowberto [db-1] base)
               before  (schema base db-1)
               granted (new-grants #(do (ws/remove-workspace-database! (:id base) db-1)
                                        (ws/add-workspace-database! (:id base) db-1)))]
           (is (not= before (schema base db-1)) "premise")
           (is (= (into #{[(login base db-1) ["public"]]}
                        (mapcat #(between % base db-1))
                        [ws other])
                  granted))
           (ws/delete-workspace! (:id other))))
       (testing "the input schemas of the base do not change"
         (is (= #{["public"]} (into #{} (map :input_schemas) (:databases (ws/get-workspace (:id base)))))))
       (testing "a workspace without a base grants nothing to another"
         (is (= 1 (count (new-grants #(create! :crowberto [db-1]))))))
       (testing "the base cannot be deleted while a workspace builds on it, also when that one is not torn down"
         (t2/update! :model/WorkspaceDatabase {:workspace_id (:id ws)} {:status :teardown_failed})
         (doseq [delete! [ws/delete-workspace! ws/abandon-teardown-failed-databases!]]
           (is (=? {:status-code 409 :error-code "workspace_is_base" :workspace_ids [(:id ws)]}
                   (ex-data (is (thrown? ExceptionInfo (delete! (:id base))))))))
         (is (=? {:databases [{:status :provisioned} {:status :provisioned}]} (ws/get-workspace (:id base))))
         (ws/delete-workspace! (:id ws))
         (is (nil? (ws/delete-workspace! (:id base)))))))))

(deftest refused-base-workspace-test
  (do-with-eligible-databases!
   (fn [db-1 db-2 grants]
     (let [base   (create! :crowberto [db-1])
           refused? (fn [message thunk]
                      (let [before (t2/select-pks-set :model/WorkspaceDatabase)]
                        (reset! grants [])
                        (is (=? {:status-code 400} (ex-data (is (thrown-with-msg? ExceptionInfo message (thunk))))))
                        (is (= [] @grants))
                        (is (= before (t2/select-pks-set :model/WorkspaceDatabase)))))]
       (testing "a workspace that does not exist"
         (refused? #"must name a workspace that you created" #(create! :crowberto [db-1] {:id Integer/MAX_VALUE})))
       (testing "a workspace of another creator"
         (refused? #"must name a workspace that you created" #(create! :rasta [db-1] base)))
       (testing "a workspace without one of the databases"
         (refused? #"is not provisioned for every database" #(create! :crowberto [db-1 db-2] base)))
       (testing "a workspace that builds on another"
         (let [ws (create! :crowberto [db-1] base)]
           (refused? #"builds on another workspace itself" #(create! :crowberto [db-1] ws))))
       (testing "adding a database that the base does not have"
         (let [ws (create! :crowberto [db-1] base)]
           (refused? #"is not provisioned for every database" #(ws/add-workspace-database! (:id ws) db-2))))
       (testing "a workspace whose database is not provisioned"
         (t2/update! :model/WorkspaceDatabase :id (wsd-id base db-1) {:status :teardown_failed})
         (refused? #"is not provisioned for every database" #(create! :crowberto [db-1] base)))))))

(deftest base-workspace-torn-down-during-the-create-test
  (testing "the create fails and leaves nothing when the base loses its login before the grant"
    (do-with-eligible-databases!
     (fn [db-1 _db-2 grants]
       (let [base (create! :crowberto [db-1])
             stub   (granting-provisioner grants)]
         (with-redefs [provisioning/dispatching-provisioner
                       (reify provisioning/Provisioner
                         (details  [_ driver db ws] (provisioning/details stub driver db ws))
                         (init!    [_ _ _ _]        (t2/update! :model/WorkspaceDatabase :id (wsd-id base db-1)
                                                                {:status :teardown_failed}))
                         (grant!   [_ _ _ _ _]      nil)
                         (revoke!  [_ _ _ _ _]      nil)
                         (destroy! [_ _ _ _]        nil))]
           (is (=? {:status-code 409 :cleanup_required false}
                   (ex-data (is (thrown-with-msg? ExceptionInfo #"no longer provisioned"
                                                  (create! :crowberto [db-1] base)))))))
         (is (= [(:id base)] (t2/select-fn-vec :workspace_id :model/WorkspaceDatabase :database_id db-1))))))))

(deftest base-workspace-removed-during-the-create-test
  (testing "the create is refused when the base loses the database after its check and before the grant"
    (do-with-committed-databases!
     (fn [db-1 db-2]
       (let [stub (granting-provisioner (atom []))]
         (with-redefs [provisioning/dispatching-provisioner stub]
           (let [base (create! :crowberto [db-1 db-2])]
             (with-redefs [provisioning/dispatching-provisioner
                           (reify provisioning/Provisioner
                             (details  [_ driver db ws] (provisioning/details stub driver db ws))
                             ;; on a connection of its own, as a request on another thread
                             (init!    [_ _ _ _]        (binding [t2.connection/*current-connectable* nil]
                                                          (ws/remove-workspace-database! (:id base) db-1)))
                             (grant!   [_ _ _ _ _]      nil)
                             (revoke!  [_ _ _ _ _]      nil)
                             (destroy! [_ _ _ _]        nil))]
               (is (=? {:status-code 409 :cleanup_required false}
                       (try
                         (create! :crowberto [db-1] base)
                         (catch ExceptionInfo e (ex-data e))))))
             (is (not (t2/exists? :model/WorkspaceDatabase :database_id db-1))))))))))
