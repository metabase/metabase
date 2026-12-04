(ns metabase-enterprise.workspaces.api.workspace-manager-test
  "HTTP smoke tests for the workspace-manager API. Permission rules are exercised at the
   model level — see workspace_test.clj and workspace_database_test.clj. These tests just
   verify routing, request/response shape, and that the model-level permission predicates
   are wired into the endpoints (one 403 spot-check is enough)."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [java-time.api :as t]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase-enterprise.workspaces.models.workspace :as workspace]
   [metabase-enterprise.workspaces.models.workspace-database :as workspace-database]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase.permissions.test-util :as perms.test-util]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(defn- with-premium-feature [f]
  (mt/with-premium-features #{:workspaces}
    (f)))

(use-fixtures :each with-premium-feature)

(defn- stub-provisioner []
  (reify provisioning/Provisioner
    (details [_ _ _ _]
      {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "stub_pass"}})
    (init! [_ _ _ _] nil)
    (grant! [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ _ _] nil)))

(deftest crud-smoke-test
  (testing "create, get, list, delete round-trip"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (let [{ws-id :id :as ws} (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                         {:name "Smoke Test" :database_ids [db-id]})]
            (is (=? {:id        pos-int?
                     :name      "Smoke Test"
                     :databases [{:database_id db-id}]
                     :creator   some?}
                    ws))
            (testing "get"
              (is (=? {:id ws-id :name "Smoke Test"}
                      (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id)))))
            (testing "list"
              (is (=? [{:id ws-id}]
                      (mt/user-http-request :crowberto :get 200 "ee/workspace-manager/"))))
            (testing "delete"
              (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id))
              (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id)))))))))

(deftest delete-workspace-pending-databases-test
  (testing "DELETE tears down a stale pending database (left by a crashed instance) like any other state"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (let [{ws-id :id} (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                  {:name "Pending" :database_ids [db-id]})
                wsd-id      (t2/select-one-pk :model/WorkspaceDatabase :workspace_id ws-id)]
            (t2/update! :model/WorkspaceDatabase {:id wsd-id}
                        {:status     :provisioning
                         :updated_at (t/minus (t/offset-date-time) (t/hours 1))})
            (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id))
            (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id))))))))

(deftest delete-workspace-during-create-test
  (testing "DELETE while a create is still provisioning answers 409 at once, and the create still succeeds"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [started  (promise)
              release  (promise)
              blocking (reify provisioning/Provisioner
                         (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                         (init!    [_ _ _ _]   (deliver started true) (deref release 30000 nil) nil)
                         (grant!   [_ _ _ _ _] nil)
                         (revoke! [_ _ _ _ _] nil)
                         (destroy! [_ _ _ _]   nil))]
          (with-redefs [provisioning/dispatching-provisioner blocking]
            (let [create (future (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                       {:name "Slow create" :database_ids [db-id]}))]
              (try
                (is (true? (deref started 10000 false)) "the create reached the warehouse step")
                (let [ws-id (t2/select-one-pk :model/Workspace :name "Slow create")]
                  (is (=? {:error-code "workspace_busy"}
                          (mt/user-http-request :crowberto :delete 409 (str "ee/workspace-manager/" ws-id))))
                  (deliver release true)
                  (is (=? {:id ws-id :databases [{:status "provisioned"}]}
                          (deref create 10000 ::timed-out))
                      "the refused delete left the create alone")
                  (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))
                (finally
                  (deliver release true)
                  (deref create 10000 nil))))))))))

(deftest delete-workspace-in-progress-test
  (testing "while a DELETE is in a database's destroy, other requests answer 409 and change nothing"
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                  :details  {}
                                                  :settings {:database-enable-workspaces true}}
                     :model/Table _ {:db_id db-id :schema "public" :active true}]
        (mt/with-model-cleanup [:model/Workspace]
          (let [create!     (fn [expected-status]
                              (mt/user-http-request :crowberto :post expected-status "ee/workspace-manager/"
                                                    {:request-options {:headers {"idempotency-key" "slow-delete"}}}
                                                    {:name "Slow delete" :database_ids [db-id]}))
                {ws-id :id} (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                              (create! 200))
                in-destroy  (promise)
                release     (promise)
                destroys    (atom 0)
                blocking    (reify provisioning/Provisioner
                              (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                              (init!    [_ _ _ _]   nil)
                              (grant!   [_ _ _ _ _] nil)
                              (revoke! [_ _ _ _ _] nil)
                              (destroy! [_ _ _ _]
                                (swap! destroys inc)
                                (deliver in-destroy true)
                                (deref release 30000 nil)
                                nil))
                row         #(t2/select-one [:model/WorkspaceDatabase :status :updated_at :output_namespace]
                                            :workspace_id ws-id)]
            (with-redefs [provisioning/dispatching-provisioner blocking]
              (let [delete (future (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))]
                (try
                  (is (true? (deref in-destroy 10000 false)) "premise: the DELETE reached the destroy")
                  (let [during (row)]
                    (is (=? {:status :deprovisioning} during))
                    (testing "a second DELETE"
                      ;; in a future: without the mark it waits for the first DELETE's per-row lock
                      (is (=? {:error-code "workspace_busy"}
                              (deref (future (mt/user-http-request :crowberto :delete 409 (str "ee/workspace-manager/" ws-id)))
                                     5000 ::still-waiting))))
                    (testing "a second DELETE with force"
                      (is (=? {:error-code "workspace_busy"}
                              (deref (future (mt/user-http-request :crowberto :delete 409 (str "ee/workspace-manager/" ws-id)
                                                                   :force true))
                                     5000 ::still-waiting))))
                    (testing "the config download"
                      (mt/user-http-request :crowberto :get 409 (str "ee/workspace-manager/" ws-id "/config")))
                    (testing "a create with the same Idempotency-Key"
                      (is (=? {:error-code "workspace_busy"
                               :message    "A create or delete of the workspace with this idempotency key is still running. Retry once it finishes."}
                              (create! 409)))
                      (is (= [ws-id] (t2/select-pks-vec :model/Workspace :idempotency_key "slow-delete"))))
                    (is (= during (row)) "the refused requests changed nothing")
                    (is (= 1 @destroys) "and reached no warehouse"))
                  (deliver release true)
                  (is (nil? (deref delete 10000 ::timed-out)) "the first DELETE finishes")
                  (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id))
                  (finally
                    (deliver release true)
                    (deref delete 10000 nil)))))))))))

(deftest delete-workspace-teardown-failure-test
  (testing "DELETE returns a 500 with the database's error and keeps the workspace when a teardown fails"
    ;; Committed `with-temp`: the teardown-failure bookkeeping writes on a fresh autocommit connection, which
    ;; cannot see rows inside the default rollback-only `with-temp` transaction.
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                  :details  {}
                                                  :settings {:database-enable-workspaces true}}
                     :model/Table _ {:db_id db-id :schema "public" :active true}]
        (mt/with-model-cleanup [:model/Workspace]
          (let [{ws-id :id} (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                              (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                    {:name "Unreachable" :database_ids [db-id]}))
                boom        (reify provisioning/Provisioner
                              (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                              (init!    [_ _ _ _]   nil)
                              (grant!   [_ _ _ _ _] nil)
                              (revoke! [_ _ _ _ _] nil)
                              (destroy! [_ _ _ _]   (throw (ex-info "Connection refused" {}))))]
            (with-redefs [provisioning/dispatching-provisioner boom]
              (is (=? {:message "Connection refused"}
                      (mt/user-http-request :crowberto :delete 500 (str "ee/workspace-manager/" ws-id)))))
            (testing "the workspace survives, its database shown as teardown_failed, and a retry deletes it"
              (is (=? {:databases [{:database_id      db-id
                                    :output_namespace "mb_iso_stub"
                                    :status           "teardown_failed"}]}
                      (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id))))
              (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))
              (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id)))))))))

(deftest delete-workspace-force-test
  (testing "DELETE ?force=true drops teardown_failed databases without a warehouse teardown"
    ;; Committed `with-temp`: the teardown-failure bookkeeping writes on a fresh autocommit connection, which
    ;; cannot see rows inside the default rollback-only `with-temp` transaction.
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                  :details  {}
                                                  :settings {:database-enable-workspaces true}}
                     :model/Table _ {:db_id db-id :schema "public" :active true}]
        (mt/with-model-cleanup [:model/Workspace]
          (let [{ws-id :id} (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                              (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                    {:name "Gone for good" :database_ids [db-id]}))
                destroys    (atom 0)
                boom        (reify provisioning/Provisioner
                              (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                              (init!    [_ _ _ _]   nil)
                              (grant!   [_ _ _ _ _] nil)
                              (revoke! [_ _ _ _ _] nil)
                              (destroy! [_ _ _ _]   (swap! destroys inc) (throw (ex-info "Connection refused" {}))))]
            (with-redefs [provisioning/dispatching-provisioner boom]
              (testing "force does not skip the teardown of a database that is not teardown_failed"
                (mt/user-http-request :crowberto :delete 500 (str "ee/workspace-manager/" ws-id) :force true)
                (is (= 1 @destroys)))
              (testing "without force, a teardown_failed database keeps failing"
                (mt/user-http-request :crowberto :delete 500 (str "ee/workspace-manager/" ws-id))
                (is (= 2 @destroys)))
              (testing "with force, the workspace is deleted without calling destroy!, and the leftovers are logged"
                (mt/with-log-messages-for-level [messages [metabase-enterprise.workspaces.provisioning :warn]]
                  (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id) :force true)
                  (is (= 2 @destroys))
                  (is (some #(re-find #"mb_iso_stub.*stub_user" (:message %)) (messages)))))
              (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id))
              (is (not (t2/exists? :model/WorkspaceDatabase :database_id db-id))
                  "no row is left to block deleting the Database"))))))))

(deftest delete-workspace-force-while-busy-abandons-nothing-test
  (testing "DELETE ?force=true while a create is still running answers 409 and keeps the teardown_failed row"
    (mt/test-helpers-set-global-values!
      (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                   :details  {}
                                                   :settings {:database-enable-workspaces true}}
                     :model/Database {db2-id :id} {:engine   :postgres
                                                   :details  {}
                                                   :settings {:database-enable-workspaces true}}]
        (mt/with-model-cleanup [:model/Workspace]
          (let [ws-id     (t2/insert-returning-pk! :model/Workspace {:name       "Forced while busy"
                                                                     :creator_id (mt/user->id :crowberto)})
                _         (t2/insert! :model/WorkspaceDatabase {:workspace_id     ws-id
                                                                :database_id      db1-id
                                                                :status           :teardown_failed
                                                                :output_namespace "left_behind"
                                                                :database_details {:user "left_user"}
                                                                :input_schemas    ["public"]})
                _         (t2/insert! :model/WorkspaceDatabase {:workspace_id     ws-id
                                                                :database_id      db2-id
                                                                :status           :provisioning
                                                                :output_namespace ""
                                                                :database_details {}
                                                                :input_schemas    ["public"]})
                statuses  #(t2/select-fn-vec :status :model/WorkspaceDatabase :workspace_id ws-id {:order-by [:id]})
                destroys  (atom 0)
                recording (reify provisioning/Provisioner
                            (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   nil)
                            (grant!   [_ _ _ _ _] nil)
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ _ _]   (swap! destroys inc)))]
            (try
              (with-redefs [provisioning/dispatching-provisioner recording]
                (testing "without force"
                  (is (=? {:error-code "workspace_busy"}
                          (mt/user-http-request :crowberto :delete 409 (str "ee/workspace-manager/" ws-id))))
                  (is (= [:teardown_failed :provisioning] (statuses))))
                (testing "with force"
                  (is (=? {:error-code "workspace_busy"}
                          (mt/user-http-request :crowberto :delete 409 (str "ee/workspace-manager/" ws-id)
                                                :force true)))
                  (is (= [:teardown_failed :provisioning] (statuses))
                      "a 409 changes nothing: the record of the leftover warehouse objects stays")
                  (is (zero? @destroys))))
              (finally
                (t2/delete! :model/WorkspaceDatabase :workspace_id ws-id)))))))))

(deftest never-started-database-test
  (testing "a never_started database is shown, refuses the config download, and a plain DELETE removes it without a warehouse call"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [ws-id     (t2/insert-returning-pk! :model/Workspace {:name       "Never started"
                                                                   :creator_id (mt/user->id :crowberto)})
              _         (t2/insert! :model/WorkspaceDatabase {:workspace_id     ws-id
                                                              :database_id      db-id
                                                              :status           :never_started
                                                              :output_namespace ""
                                                              :database_details {}
                                                              :input_schemas    ["public"]})
              calls     (atom [])
              recording (reify provisioning/Provisioner
                          (details  [_ _ _ _]   (swap! calls conj :details)
                            {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                          (init!    [_ _ _ _]   nil)
                          (grant!   [_ _ _ _ _] nil)
                          (revoke! [_ _ _ _ _] nil)
                          (destroy! [_ _ _ _]   (swap! calls conj :destroy)))]
          (with-redefs [provisioning/dispatching-provisioner recording]
            (is (=? {:databases [{:database_id db-id :status "never_started"}]}
                    (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id))))
            (mt/user-http-request :crowberto :get 409 (str "ee/workspace-manager/" ws-id "/config"))
            (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id))
            (mt/user-http-request :crowberto :get 404 (str "ee/workspace-manager/" ws-id))
            (is (= [] @calls)
                "no destroy and no details call: the computed names may belong to another Metabase instance")))))))

(deftest delete-workspace-teardown-conflict-test
  (testing "DELETE passes a database's 409 from teardown through, so the caller can tell retry-later from broken"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [{ws-id :id} (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                            (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                  {:name "Session open" :database_ids [db-id]}))
              busy        (reify provisioning/Provisioner
                            (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                            (init!    [_ _ _ _]   nil)
                            (grant!   [_ _ _ _ _] nil)
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ _ _ _]   (throw (ex-info "1 session(s) of the workspace user are still open"
                                                                  {:status-code 409}))))]
          (with-redefs [provisioning/dispatching-provisioner busy]
            (is (=? {:message "1 session(s) of the workspace user are still open"}
                    (mt/user-http-request :crowberto :delete 409 (str "ee/workspace-manager/" ws-id)))))
          (testing "the workspace survives and a retry deletes it"
            (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id))
            (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
              (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))))))))

(deftest create-workspace-provisioning-failure-test
  (testing "POST / never returns 200 when provisioning fails"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (letfn [(provisioner [init-error destroy-error]
                  (reify provisioning/Provisioner
                    (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                    (init!    [_ _ _ _]   (throw init-error))
                    (grant!   [_ _ _ _ _] nil)
                    (revoke! [_ _ _ _ _] nil)
                    (destroy! [_ _ _ _]   (when destroy-error (throw destroy-error)))))
                (create! [status-code]
                  (mt/user-http-request :crowberto :post status-code "ee/workspace-manager/"
                                        {:name "Failing" :database_ids [db-id]}))]
          (doseq [status-code [409 412]]
            (testing (str "a database's " status-code " reaches the caller")
              (with-redefs [provisioning/dispatching-provisioner
                            (provisioner (ex-info "refused" {:status-code status-code}) nil)]
                (is (=? {:message "refused" :cleanup_required false}
                        (create! status-code))))))
          (testing "an error without a status code is a 500"
            (with-redefs [provisioning/dispatching-provisioner (provisioner (ex-info "boom" {}) nil)]
              (is (=? {:message "boom" :cleanup_required false}
                      (create! 500)))))
          (is (not (t2/exists? :model/Workspace :name "Failing"))
              "a create whose cleanup succeeded leaves no workspace")
          (testing "a failed cleanup is a 500 that says the kept workspace needs a delete"
            (with-redefs [provisioning/dispatching-provisioner
                          (provisioner (ex-info "refused" {:status-code 409}) (ex-info "warehouse down" {}))]
              (let [response (create! 500)
                    kept-id  (t2/select-one-pk :model/Workspace :name "Failing")]
                (is (=? {:message "refused; warehouse down" :cleanup_required true} response))
                (is (= kept-id (:workspace_id response))
                    "the 500 names the kept workspace, so the client can delete it")))
            (let [ws-id (t2/select-one-pk :model/Workspace :name "Failing")]
              (is (some? ws-id))
              (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id))))))))))

(deftest create-workspace-row-delete-failure-test
  (testing "POST / is a 500 that asks for a delete when the warehouse is clean but the Workspace row stays"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [failing (reify provisioning/Provisioner
                        (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                        (init!    [_ _ _ _]   (throw (ex-info "refused" {:status-code 409})))
                        (grant!   [_ _ _ _ _] nil)
                        (revoke! [_ _ _ _ _] nil)
                        (destroy! [_ _ _ _]   nil))]
          (with-redefs [provisioning/dispatching-provisioner failing
                        workspace/delete-workspace!          (fn [_id] (throw (ex-info "app db down" {})))]
            (is (=? {:message "refused; Could not delete the workspace row." :cleanup_required true}
                    (mt/user-http-request :crowberto :post 500 "ee/workspace-manager/"
                                          {:name "Row kept" :database_ids [db-id]}))))
          (let [ws-id (t2/select-one-pk :model/Workspace :name "Row kept")]
            (is (some? ws-id) "the Workspace row is kept, so the caller must delete it")
            (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
              (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))))))))

(deftest create-workspace-second-database-failure-test
  (testing "POST / with two databases: the second fails to provision, and the first one's warehouse objects are torn down"
    (mt/with-temp [:model/Database {db1-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db1-id :schema "public" :active true}
                   :model/Database {db2-id :id} {:engine   :postgres
                                                 :details  {}
                                                 :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db2-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (let [inited    (atom #{})
              destroyed (atom #{})
              failing   (reify provisioning/Provisioner
                          (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                          (init!    [_ _ db _]
                            (when (= db2-id (:id db))
                              (throw (ex-info "refused" {:status-code 409})))
                            (swap! inited conj (:id db)))
                          (grant!   [_ _ _ _ _] nil)
                          (revoke! [_ _ _ _ _] nil)
                          (destroy! [_ _ db _]  (swap! destroyed conj (:id db))))]
          (with-redefs [provisioning/dispatching-provisioner failing]
            (is (=? {:message "refused" :cleanup_required false}
                    (mt/user-http-request :crowberto :post 409 "ee/workspace-manager/"
                                          {:name "Two" :database_ids [db1-id db2-id]}))))
          (is (= #{db1-id} @inited) "the first database was provisioned before the second failed")
          (is (contains? @destroyed db1-id) "the first database's warehouse objects are torn down")
          (is (not (t2/exists? :model/Workspace :name "Two")))
          (is (not (t2/exists? :model/WorkspaceDatabase :database_id [:in [db1-id db2-id]]))))))))

(deftest create-workspace-with-database-ids-test
  (testing "POST / attaches and provisions the given databases (each must be eligible) with their schemas"
    (mt/with-temp [:model/Database {eligible-id :id} {:engine   :postgres
                                                      :details  {}
                                                      :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id eligible-id :schema "public" :active true}
                   :model/Table _ {:db_id eligible-id :schema "analytics" :active true}
                   :model/Database {ineligible-id :id} {:engine :postgres :details {}}
                   :model/Database {tableless-id :id} {:engine   :postgres
                                                       :details  {}
                                                       :settings {:database-enable-workspaces true}}]
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (is (=? {:databases [{:database_id   eligible-id
                                :input_schemas ["analytics" "public"]
                                :status        "provisioned"}]}
                  (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                        {:name "With dbs" :database_ids [eligible-id]})))
          (testing "an ineligible database is rejected"
            (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                  {:name "Nope" :database_ids [ineligible-id]}))
          (testing "a database with no synced schemas is rejected"
            (is (=? #".*no synced schemas.*"
                    (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                          {:name "Nope" :database_ids [tableless-id]}))))
          (testing "at least one database is required"
            (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                  {:name "Nope" :database_ids []})))))))

(deftest create-workspace-over-long-name-returns-400-test
  (testing "POST / with a name longer than 254 characters returns 400"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (testing "a 254-character name is accepted"
            (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                  {:name (apply str (repeat 254 "n")) :database_ids [db-id]}))
          (testing "a 255-character name is a 400 that names the field"
            (is (=? {:errors {:name some?}}
                    (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                          {:name (apply str (repeat 255 "n")) :database_ids [db-id]}))))
          (testing "a 300-character name is a 400"
            (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                  {:name (apply str (repeat 300 "n")) :database_ids [db-id]}))
          (testing "the limit counts UTF-16 code units, so 128 two-unit characters are a 400 that names the unit"
            (is (=? {:errors          {:name #".*at most 254 UTF-16 code units.*"}
                     :specific-errors {:name [#".*at most 254 UTF-16 code units.*"]}}
                    (mt/user-http-request :crowberto :post 400 "ee/workspace-manager/"
                                          {:name (apply str (repeat 128 "\uD83D\uDE00")) :database_ids [db-id]}))))
          (testing "no over-long name reached the app DB"
            (is (= [254]
                   (t2/select-fn-vec (comp count :name) :model/Workspace
                                     :id [:in (t2/select-fn-set :workspace_id :model/WorkspaceDatabase
                                                                :database_id db-id)])))))))))

(deftest rename-workspace-over-long-name-returns-400-test
  (testing "PUT /:id with a name longer than 254 characters returns 400 and keeps the name"
    (mt/with-temp [:model/Workspace {ws-id :id} {:name "Before"}]
      (is (=? {:name (apply str (repeat 254 "n"))}
              (mt/user-http-request :crowberto :put 200 (str "ee/workspace-manager/" ws-id)
                                    {:name (apply str (repeat 254 "n"))})))
      (is (=? {:errors {:name some?}}
              (mt/user-http-request :crowberto :put 400 (str "ee/workspace-manager/" ws-id)
                                    {:name (apply str (repeat 255 "n"))})))
      (testing "the limit counts UTF-16 code units, so 128 two-unit characters are a 400 that names the unit"
        (is (=? {:errors          {:name #".*at most 254 UTF-16 code units.*"}
                 :specific-errors {:name [#".*at most 254 UTF-16 code units.*"]}}
                (mt/user-http-request :crowberto :put 400 (str "ee/workspace-manager/" ws-id)
                                      {:name (apply str (repeat 128 "\uD83D\uDE00"))}))))
      (is (= 254 (count (t2/select-one-fn :name :model/Workspace :id ws-id)))))))

;;; ------------------------------------------ Idempotency-Key -------------------------------------------------

(defn- counting-provisioner
  "A stub provisioner whose `init!` (one call per provisioned database) counts its
  calls in `inits` and then runs `on-init`."
  [inits on-init]
  (reify provisioning/Provisioner
    (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
    (init!    [_ _ _ _]   (swap! inits inc) (on-init) nil)
    (grant!   [_ _ _ _ _] nil)
    (revoke! [_ _ _ _ _] nil)
    (destroy! [_ _ _ _]   nil)))

(defn- create-with-key [expected-status idempotency-key ws-name db-id]
  (mt/user-http-request :crowberto :post expected-status "ee/workspace-manager/"
                        {:request-options {:headers {"idempotency-key" idempotency-key}}}
                        {:name ws-name :database_ids [db-id]}))

(defn- do-with-eligible-database!
  "Call `f` with the id of a committed Database that is eligible for workspaces.
  Afterwards, delete that Database and every Workspace that `f` created. Not
  `mt/with-temp`: that runs its body in a rollback-only transaction which the request
  threads of these tests would inherit and share, so concurrent creates would not race
  in separate transactions."
  [f]
  (let [db-id (t2/insert-returning-pk! :model/Database {:name     (mt/random-name)
                                                        :engine   :postgres
                                                        :details  {}
                                                        :settings {:database-enable-workspaces true}})]
    ;; a synced table, so the database has an input schema and create does not refuse it
    (t2/insert! :model/Table {:db_id db-id :schema "public" :name "t" :active true})
    (try
      (mt/with-model-cleanup [:model/Workspace]
        (f db-id))
      (finally
        (t2/delete! :model/Database :id db-id)))))

(deftest create-idempotency-retry-after-success-test
  (testing "a retry with the same Idempotency-Key returns the first workspace and provisions nothing"
    (do-with-eligible-database!
     (fn [db-id]
       (let [inits (atom 0)]
         (with-redefs [provisioning/dispatching-provisioner (counting-provisioner inits (constantly nil))]
           (let [first-ws (create-with-key 200 "retry-after-success" "Retried" db-id)
                 retry-ws (create-with-key 200 "retry-after-success" "Retried" db-id)]
             (is (=? {:id pos-int? :databases [{:status "provisioned"}]} first-ws))
             (is (= first-ws retry-ws)
                 "the retry gets the same response as the original create")
             (is (= 1 @inits))
             (is (= 1 (t2/count :model/Workspace :idempotency_key "retry-after-success"))))))))))

(deftest create-idempotency-retry-while-in-flight-test
  (testing "a retry while the first create is still provisioning answers 409 workspace_busy and provisions nothing"
    (do-with-eligible-database!
     (fn [db-id]
       (let [inits   (atom 0)
             started (promise)
             release (promise)]
         (with-redefs [provisioning/dispatching-provisioner (counting-provisioner
                                                             inits
                                                             #(do (deliver started true)
                                                                  (deref release 30000 nil)))]
           (let [create (future (create-with-key 200 "retry-in-flight" "Slow" db-id))]
             (try
               (is (true? (deref started 10000 false)) "the first create reached the warehouse step")
               (is (=? {:error-code "workspace_busy"}
                       (create-with-key 409 "retry-in-flight" "Slow" db-id)))
               (deliver release true)
               (is (=? {:databases [{:status "provisioned"}]}
                       (deref create 10000 ::timed-out))
                   "the refused retry left the first create alone")
               (is (= 1 @inits))
               (finally
                 (deliver release true)
                 (deref create 10000 nil))))))))))

(deftest create-idempotency-retry-after-failure-test
  (testing "a create that failed and deleted its workspace frees the key: a retry provisions again"
    (do-with-eligible-database!
     (fn [db-id]
       (let [inits (atom 0)]
         (with-redefs [provisioning/dispatching-provisioner (counting-provisioner
                                                             inits
                                                             #(throw (ex-info "Connection refused" {})))]
           (is (=? {:message "Connection refused"}
                   (create-with-key 500 "retry-after-failure" "Flaky" db-id)))
           (is (zero? (t2/count :model/Workspace :idempotency_key "retry-after-failure"))))
         (with-redefs [provisioning/dispatching-provisioner (counting-provisioner inits (constantly nil))]
           (is (=? {:databases [{:status "provisioned"}]}
                   (create-with-key 200 "retry-after-failure" "Flaky" db-id))))
         (is (= 2 @inits))
         (is (= 1 (t2/count :model/Workspace :idempotency_key "retry-after-failure"))
             "the retry's workspace holds the freed key"))))))

(deftest create-idempotency-retry-of-kept-empty-workspace-test
  (testing "a kept workspace with no databases (cleanup removed them, deleting the row failed) is a failed create: the retry answers 500"
    (do-with-eligible-database!
     (fn [db-id]
       (mt/with-temp [:model/Workspace {ws-id :id} {:name            "Kept empty"
                                                    :creator_id      (mt/user->id :crowberto)
                                                    :idempotency_key "kept-empty"}]
         (is (=? {:workspace_id ws-id :cleanup_required true}
                 (create-with-key 500 "kept-empty" "Kept empty" db-id))))))))

(deftest create-idempotency-retry-after-failed-cleanup-test
  (testing "a retry of a create whose provisioning and cleanup both failed answers 500 with the same workspace_id, and provisions nothing"
    (do-with-eligible-database!
     (fn [db-id]
       (let [inits  (atom 0)
             wedged (reify provisioning/Provisioner
                      (details  [_ _ _ _]   {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                      (init!    [_ _ _ _]   (swap! inits inc) (throw (ex-info "Connection refused" {})))
                      (grant!   [_ _ _ _ _] nil)
                      (revoke! [_ _ _ _ _] nil)
                      (destroy! [_ _ _ _]   (throw (ex-info "warehouse down" {}))))]
         (with-redefs [provisioning/dispatching-provisioner wedged]
           (let [{ws-id :workspace_id :as failed} (create-with-key 500 "retry-after-failed-cleanup" "Wedged" db-id)]
             (is (=? {:workspace_id pos-int? :cleanup_required true} failed)
                 "the first create kept the workspace and says so")
             (is (=? {:databases [{:status "teardown_failed"}]}
                     (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id))))
             ;; no busy check counts a `teardown_failed` row, so the retry is not a 409, at any age of the row
             (is (=? {:workspace_id ws-id :cleanup_required true}
                     (create-with-key 500 "retry-after-failed-cleanup" "Wedged" db-id)))
             (is (= 1 @inits) "the retry provisioned nothing")
             (is (= 1 (t2/count :model/Workspace :idempotency_key "retry-after-failed-cleanup"))
                 "the key stays on the kept workspace")
             (testing "deleting the kept workspace finishes the cleanup"
               (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                 (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))))))))))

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

(deftest create-idempotency-retry-after-cleanup-failed-before-a-destroy-test
  (testing "a retry of a create whose cleanup failed without a failed destroy answers the 500 that says to delete the workspace, never 200 and never 409"
    (do-with-eligible-database!
     (fn [db1-id]
       (do-with-eligible-database!
        (fn [db2-id]
          (letfn [(failing-init [failing-db-id details-calls failing-details-call]
                    (reify provisioning/Provisioner
                      (details  [_ _ _ _]
                        (when (= failing-details-call (swap! details-calls inc))
                          (throw (ex-info "details failed" {})))
                        {:schema "mb_iso_stub" :database_details {:user "stub_user"}})
                      (init!    [_ _ db _]  (when (= failing-db-id (:id db))
                                              (throw (ex-info "Connection refused" {}))))
                      (grant!   [_ _ _ _ _] nil)
                      (revoke! [_ _ _ _ _] nil)
                      (destroy! [_ _ _ _]   nil)))
                  (create! [idempotency-key]
                    (mt/user-http-request-full-response
                     :crowberto :post "ee/workspace-manager/"
                     {:request-options {:headers {"idempotency-key" idempotency-key}}}
                     {:name "Half cleaned" :database_ids [db1-id db2-id]}))
                  (check! [idempotency-key provisioner lock expected-statuses]
                    (let [{ws-id :workspace_id :as failed}
                          (with-redefs [provisioning/dispatching-provisioner          provisioner
                                        provisioning/do-with-workspace-database-lock lock]
                            (:body (create! idempotency-key)))]
                      (is (=? {:workspace_id pos-int? :cleanup_required true} failed)
                          "the first create kept the workspace and says so")
                      (is (= expected-statuses
                             (t2/select-fn->fn :database_id :status :model/WorkspaceDatabase :workspace_id ws-id)))
                      (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
                        (let [{:keys [status body]} (create! idempotency-key)]
                          (is (= 500 status) (str "body " (pr-str body)))
                          (is (=? {:workspace_id ws-id :cleanup_required true} body))
                          (is (not= "workspace_busy" (:error-code body))))
                        (testing "a delete is not refused as busy"
                          (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id))))))]
            (testing "the teardown of a provisioned row fails at its lock"
              ;; the first lock of the first database's row is its provisioning, the second is its teardown
              (check! "cleanup-lock-provisioned"
                      (failing-init db2-id (atom 0) nil)
                      (lock-that-fails-once db1-id 2)
                      {db1-id :teardown_failed}))
            (testing "the delete of a never-started row fails at its lock"
              (check! "cleanup-lock-never-started"
                      (failing-init db1-id (atom 0) nil)
                      (lock-that-fails-once db2-id 1)
                      {db2-id :never_started}))
            (testing "the teardown of the row whose provisioning failed cannot compute its identifiers"
              ;; the first details call is the first database's provisioning, the second is its teardown
              (check! "cleanup-details"
                      (failing-init db1-id (atom 0) 2)
                      provisioning/do-with-workspace-database-lock
                      {db1-id :teardown_failed})))))))))

(deftest create-without-idempotency-key-test
  (testing "without an Idempotency-Key, two identical creates make two workspaces"
    (do-with-eligible-database!
     (fn [db-id]
       (let [inits (atom 0)]
         (with-redefs [provisioning/dispatching-provisioner (counting-provisioner inits (constantly nil))]
           (let [a (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                         {:name "Twin" :database_ids [db-id]})
                 b (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                         {:name "Twin" :database_ids [db-id]})]
             (is (not= (:id a) (:id b)))
             (is (= 2 @inits)))))))))

(deftest create-idempotency-concurrent-test
  (testing "two concurrent creates with the same Idempotency-Key provision once"
    (do-with-eligible-database!
     (fn [db-id]
       (let [inits   (atom 0)
             go      (promise)
             release (promise)]
         (with-redefs [provisioning/dispatching-provisioner (counting-provisioner
                                                             inits
                                                             #(deref release 30000 nil))]
           (let [first-done (promise)
                 request    #(do @go
                                 (let [response (mt/user-http-request-full-response
                                                 :crowberto :post "ee/workspace-manager/"
                                                 {:request-options {:headers {"idempotency-key" "concurrent"}}}
                                                 {:name "Concurrent" :database_ids [db-id]})]
                                   (deliver first-done true)
                                   response))
                 creates    [(future (request)) (future (request))]
                 _          (deliver go true)
                 ;; the winner blocks in provisioning until released, so the request
                 ;; that answers first is the loser; then let the winner finish
                 _          (deref first-done 10000 nil)
                 _          (deliver release true)
                 statuses   (mapv #(:status (deref % 30000 nil)) creates)
                 ids        (into #{} (keep #(get-in (deref %) [:body :id])) creates)]
             (is (every? #{200 409} statuses))
             (is (some #{200} statuses))
             (is (= 1 (count ids)) "every 200 is the same workspace")
             (is (= 1 @inits))
             (is (= 1 (t2/count :model/Workspace :idempotency_key "concurrent"))))))))))

(deftest create-idempotency-retry-racing-a-failed-create-hides-the-app-db-error-test
  (testing "a same-key retry whose insert hits the key of a create that then fails and deletes its workspace answers 409 workspace_busy, without the app-DB constraint error"
    (do-with-eligible-database!
     (fn [db-id]
       (let [k              (str "race-" (random-uuid))
             inits          (atom 0)
             in-init        (promise)
             release-init   (promise)
             lookup-waiting (promise)
             first-done     (promise)
             lookup         ws.db/workspace-id-by-idempotency-key
             request        #(mt/user-http-request-full-response
                              :crowberto :post "ee/workspace-manager/"
                              {:request-options {:headers {"idempotency-key" k}}}
                              {:name "Raced" :database_ids [db-id]})]
         (with-redefs [provisioning/dispatching-provisioner  (counting-provisioner
                                                              inits
                                                              #(when (= 1 @inits)
                                                                 (deliver in-init true)
                                                                 (deref release-init 30000 nil)
                                                                 (throw (ex-info "Connection refused" {}))))
                       ws.db/workspace-id-by-idempotency-key (fn [creator-id idempotency-key]
                                                               (deliver lookup-waiting true)
                                                               (deref first-done 30000 nil)
                                                               (lookup creator-id idempotency-key))]
           (let [first-create (future (try (request) (finally (deliver first-done true))))]
             (try
               (is (true? (deref in-init 10000 false)) "the first create reached the warehouse step")
               (let [retry (future (request))]
                 (is (true? (deref lookup-waiting 10000 false)) "the retry's insert hit the key")
                 (deliver release-init true)
                 (is (=? {:status 500 :body {:message "Connection refused" :cleanup_required false}}
                         (deref first-create 30000 nil))
                     "the first create failed and deleted its workspace")
                 (let [{:keys [status body]} (deref retry 30000 nil)]
                   (is (= 409 status) (str "body " (pr-str body)))
                   (is (=? {:error-code "workspace_busy"} body))
                   (is (not (re-find (re-pattern (str "(?i)duplicate key|unique index|idx_workspace_idempotency_key|" k))
                                     (pr-str body)))
                       "the answer names neither the index nor the key")))
               (is (= 1 @inits) "the retry provisioned nothing")
               (testing "the key is free, so the next retry creates the workspace"
                 (is (=? {:status 200 :body {:databases [{:status "provisioned"}]}} (request))))
               (finally
                 (deliver release-init true)
                 (deliver first-done true)))))))))
  (testing "a duplicate key on another unique index is not answered as workspace_busy"
    (do-with-eligible-database!
     (fn [db-id]
       (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
         ;; the same database twice violates the unique index on (workspace_id, database_id)
         (let [{:keys [status body]} (mt/user-http-request-full-response
                                      :crowberto :post "ee/workspace-manager/"
                                      {:request-options {:headers {"idempotency-key" "other-index"}}}
                                      {:name "Twice" :database_ids [db-id db-id]})]
           (is (= 500 status))
           (is (not= "workspace_busy" (:error-code body)))
           (is (zero? (t2/count :model/Workspace :idempotency_key "other-index")))))))))

(deftest create-idempotency-key-validation-test
  (testing "a blank or overlong Idempotency-Key, or one with surrounding whitespace, is a 400 and creates nothing"
    (do-with-eligible-database!
     (fn [db-id]
       (with-redefs [provisioning/dispatching-provisioner (counting-provisioner (atom 0) (constantly nil))]
         (doseq [bad-key ["   " (apply str (repeat 256 "k")) "k " " k"]]
           (create-with-key 400 bad-key "Bad key" db-id))
         (is (zero? (t2/count :model/Workspace :name "Bad key")))
         (testing "255 characters is allowed"
           (create-with-key 200 (apply str (repeat 255 "k")) "Long key" db-id)))))))

(defn- pausing-before-nth-provision!
  "A replacement for `provisioning/provision-workspace-database!` whose `n`th call delivers
  its row id to `paused`, then waits for `resume`, before the row's provisioning starts."
  [n paused resume]
  (let [provision! provisioning/provision-workspace-database!
        calls      (atom 0)]
    (fn [wsd-id provisioner]
      (when (= n (swap! calls inc))
        (deliver paused wsd-id)
        (deref resume 30000 nil))
      (provision! wsd-id provisioner))))

(deftest create-idempotency-retry-before-database-provisioning-test
  (testing "a same-key retry before a database's provisioning starts in the first create gets 409 workspace_busy, never the 500 that says to delete the workspace"
    (doseq [[n window] [[1 "before the first database's provisioning starts"]
                        [2 "after the first database is provisioned, before the second's starts"]]]
      (testing window
        (do-with-eligible-database!
         (fn [db1-id]
           (do-with-eligible-database!
            (fn [db2-id]
              (let [idempotency-key (str "retry-before-provisioning-" n)
                    paused          (promise)
                    resume          (promise)
                    create!         #(mt/user-http-request-full-response
                                      :crowberto :post "ee/workspace-manager/"
                                      {:request-options {:headers {"idempotency-key" idempotency-key}}}
                                      {:name "Gated" :database_ids [db1-id db2-id]})]
                (with-redefs [provisioning/dispatching-provisioner       (stub-provisioner)
                              provisioning/provision-workspace-database! (pausing-before-nth-provision! n paused resume)]
                  (let [create (future (create!))]
                    (try
                      (is (some? (deref paused 10000 nil)) "the first create paused before a database's provisioning started")
                      (let [{:keys [status body]} (create!)]
                        (is (= 409 status) (str "body " (pr-str body)))
                        (is (=? {:error-code "workspace_busy"} body)))
                      (deliver resume true)
                      (is (=? {:status 200 :body {:databases [{:status "provisioned"} {:status "provisioned"}]}}
                              (deref create 10000 ::timed-out))
                          "the first create still finishes")
                      (finally
                        (deliver resume true)
                        (deref create 10000 nil))))))))))))))

(deftest create-idempotency-retry-during-a-create-longer-than-the-busy-window-test
  (testing "a same-key retry after the first database is provisioned, before the second's starts"
    (do-with-eligible-database!
     (fn [db1-id]
       (do-with-eligible-database!
        (fn [db2-id]
          (let [paused  (promise)
                resume  (promise)
                create! #(mt/user-http-request-full-response
                          :crowberto :post "ee/workspace-manager/"
                          {:request-options {:headers {"idempotency-key" "retry-long-create"}}}
                          {:name "Long create" :database_ids [db1-id db2-id]})
                old     (t/minus (t/offset-date-time) (t/minutes 16))]
            (with-redefs [provisioning/dispatching-provisioner       (stub-provisioner)
                          provisioning/provision-workspace-database! (pausing-before-nth-provision! 2 paused resume)]
              (let [create (future (create!))]
                (try
                  (let [wsd2-id (deref paused 20000 nil)
                        ws-id   (t2/select-one-fn :workspace_id :model/WorkspaceDatabase :id wsd2-id)]
                    (is (some? wsd2-id) "the first create paused before the second database's provisioning started")
                    (testing "when only the unfinished database's row is older than the busy window, answers 409 workspace_busy"
                      ;; the create wrote the second database's row only at the insert
                      (t2/update! :model/WorkspaceDatabase {:id wsd2-id} {:updated_at old})
                      (let [{:keys [status body]} (create!)]
                        (is (= 409 status) (str "body " (pr-str body)))
                        (is (=? {:error-code "workspace_busy"} body))))
                    (testing "when every row of the workspace is older than the busy window, the create counts as crashed"
                      (t2/update! :model/WorkspaceDatabase {:workspace_id ws-id} {:updated_at old})
                      (is (=? {:status 500 :body {:workspace_id ws-id :cleanup_required true}}
                              (create!)))))
                  (deliver resume true)
                  (is (=? {:status 200 :body {:databases [{:status "provisioned"} {:status "provisioned"}]}}
                          (deref create 10000 ::timed-out))
                      "the first create still finishes")
                  (finally
                    (deliver resume true)
                    (deref create 10000 nil))))))))))))

(deftest create-idempotency-retry-while-database-turns-unprovisioned-test
  (testing "a same-key retry whose database turns unprovisioned right after the retry's first status query still gets 409, never the 500 that says to delete the workspace"
    (do-with-eligible-database!
     (fn [db-id]
       (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
         (let [{ws-id :id} (create-with-key 200 "retry-turns-unprovisioned" "Racing" db-id)
               exists?     t2/exists?
               failed?     (atom false)]
           ;; the first create has inserted the row and is provisioning it
           (t2/update! :model/WorkspaceDatabase {:workspace_id ws-id}
                       {:status :provisioning :updated_at (t/offset-date-time)})
           ;; the provisioning fails and `provision-workspace-database!` commits `:unprovisioned` just after
           ;; the retry's first WorkspaceDatabase status query
           (with-redefs [t2/exists? (fn [model & args]
                                      (let [result (apply exists? model args)]
                                        (when (and (= :model/WorkspaceDatabase model)
                                                   (compare-and-set! failed? false true))
                                          (t2/update! :model/WorkspaceDatabase {:workspace_id ws-id}
                                                      {:status :unprovisioned}))
                                        result))]
             (is (=? {:error-code "workspace_busy"}
                     (create-with-key 409 "retry-turns-unprovisioned" "Racing" db-id))))
           (is (true? @failed?) "the row turned unprovisioned during the retry")))))))

(deftest create-idempotency-retry-of-stale-workspace-test
  (testing "a retry whose workspace has only rows older than 15 minutes that are not provisioned answers the 500 that says to delete the workspace"
    (doseq [status [:provisioning :unprovisioned]]
      (testing status
        (do-with-eligible-database!
         (fn [db-id]
           (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
             (let [idempotency-key (str "retry-stale-" (name status))
                   {ws-id :id}     (create-with-key 200 idempotency-key "Crashed" db-id)]
               (t2/update! :model/WorkspaceDatabase {:workspace_id ws-id}
                           {:status     status
                            :updated_at (t/minus (t/offset-date-time) (t/hours 1))})
               (is (=? {:workspace_id ws-id :cleanup_required true}
                       (create-with-key 500 idempotency-key "Crashed" db-id)))))))))))

(deftest rename-workspace-test
  (testing "PUT /:id renames a workspace and returns the updated WorkspaceResponse"
    (mt/with-temp [:model/Workspace {ws-id :id} {:name "Before"}]
      (is (=? {:id ws-id :name "After"}
              (mt/user-http-request :crowberto :put 200 (str "ee/workspace-manager/" ws-id) {:name "After"})))
      (is (= "After" (t2/select-one-fn :name :model/Workspace :id ws-id)))
      (testing "404 for a missing id"
        (mt/user-http-request :crowberto :put 404 "ee/workspace-manager/13371337" {:name "X"})))))

(deftest download-config-endpoint-test
  (testing "GET /:id/config"
    (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :details {}}
                   :model/Workspace {ws-id :id} {:name "Cfg WS"}
                   :model/WorkspaceDatabase _ {:workspace_id     ws-id
                                               :database_id      db-id
                                               :database_details {}
                                               :output_namespace ""
                                               :input_schemas    ["public"]
                                               :status           :provisioned}]
      (testing "returns application/x-yaml with an attachment Content-Disposition"
        (is (=? {:status  200
                 :headers {"Content-Type"        "application/x-yaml"
                           "Content-Disposition" "attachment; filename=\"config.yml\""}}
                (mt/user-http-request-full-response
                 :crowberto :get 200 (str "ee/workspace-manager/" ws-id "/config")))))
      (testing "422, not a retryable 409, when an emitted value contains a template form"
        (t2/update! :model/Workspace :id ws-id {:name "Cfg {{env HOME}}"})
        (mt/user-http-request :crowberto :get 422 (str "ee/workspace-manager/" ws-id "/config"))
        (t2/update! :model/Workspace :id ws-id {:name "Cfg WS"}))
      (testing "422, not a retryable 409, when only an admin can fix the database's connection settings"
        (t2/update! :model/Database :id db-id {:details {:additional-options "user=parent_admin"}})
        (mt/user-http-request :crowberto :get 422 (str "ee/workspace-manager/" ws-id "/config"))
        (t2/update! :model/Database :id db-id {:details {}}))
      (testing "409 when a database is not :provisioned"
        (t2/update! :model/WorkspaceDatabase :workspace_id ws-id {:status :unprovisioned})
        (mt/user-http-request :crowberto :get 409 (str "ee/workspace-manager/" ws-id "/config")))
      (testing "404 for a missing workspace"
        (mt/user-http-request :crowberto :get 404 "ee/workspace-manager/13371337/config")))))

(deftest download-config-without-databases-is-refused-test
  (testing "GET /:id/config refuses a workspace with no databases, because the config schema requires at least one"
    (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :details {}}
                   :model/Workspace {ws-id :id} {:name "Emptied WS"}
                   :model/WorkspaceDatabase {wsd-id :id} {:workspace_id     ws-id
                                                          :database_id      db-id
                                                          :database_details {}
                                                          :output_namespace "mb_iso_stub"
                                                          :input_schemas    ["public"]
                                                          :status           :provisioned}]
      (testing "with a provisioned database, the config downloads"
        (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id "/config")))
      (t2/delete! :model/WorkspaceDatabase :id wsd-id)
      (testing "with no databases left, the config is a 422: waiting does not help"
        (is (= (str "Workspace \"Emptied WS\" has no databases, so it has no config to download. Delete the "
                    "workspace and create a new one.")
               (mt/user-http-request :crowberto :get 422 (str "ee/workspace-manager/" ws-id "/config"))))))))

(deftest download-config-after-interrupted-delete-test
  (testing "a DELETE that tears down every database but fails to delete the workspace leaves a workspace with no databases"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (let [{ws-id :id} (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                  {:name "Half deleted" :database_ids [db-id]})]
            (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id "/config"))
            (mt/with-dynamic-fn-redefs [workspace/delete-workspace! (fn [_id] (throw (ex-info "app DB is down" {})))]
              (mt/user-http-request :crowberto :delete 500 (str "ee/workspace-manager/" ws-id)))
            (is (=? {:databases []}
                    (mt/user-http-request :crowberto :get 200 (str "ee/workspace-manager/" ws-id))))
            (testing "its config is a 422"
              (mt/user-http-request :crowberto :get 422 (str "ee/workspace-manager/" ws-id "/config")))
            (testing "a second DELETE removes it, as the message says"
              (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))))))))

(deftest download-config-local-file-ssl-root-cert-test
  (testing "GET /:id/config answers 422 naming the database when its SSL root certificate is a file on the server"
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[{db-id :id}] (database/create-databases! [{:name    "Cert DW" :engine :postgres
                                                        :details {:ssl                   true
                                                                  :ssl-root-cert-options "local"
                                                                  :ssl-root-cert-path    "/nonexistent/fe103/root.crt"}}])]
        (mt/with-temp [:model/Workspace {ws-id :id} {:name "Cert WS"}
                       :model/WorkspaceDatabase _ {:workspace_id     ws-id
                                                   :database_id      db-id
                                                   :database_details {}
                                                   :output_namespace ""
                                                   :input_schemas    ["public"]
                                                   :status           :provisioned}]
          (is (= (str "The SSL root certificate of database \"Cert DW\" is a file on this instance's server, which "
                      "workspaces don't copy. Upload the file in the database's connection settings instead.")
                 (mt/user-http-request :crowberto :get 422 (str "ee/workspace-manager/" ws-id "/config")))))))))

(defmacro ^:private with-data-analyst [& body]
  `(perms.test-util/with-data-analyst-role! (mt/user->id :rasta) ~@body))

(deftest endpoints-are-superuser-only-test
  (testing "All workspace-manager endpoints reject non-superusers, even Data Analysts"
    (mt/with-temp [:model/Workspace {ws-id :id} {}]
      (with-data-analyst
        (mt/user-http-request :rasta :get 403 "ee/workspace-manager/")
        (mt/user-http-request :rasta :get 403 (str "ee/workspace-manager/" ws-id))
        (mt/user-http-request :rasta :post 403 "ee/workspace-manager/"
                              {:name "Nope" :database_ids [(mt/id)]})
        (mt/user-http-request :rasta :put 403 (str "ee/workspace-manager/" ws-id) {:name "Nope"})
        (mt/user-http-request :rasta :get 403 (str "ee/workspace-manager/" ws-id "/config"))
        (mt/user-http-request :rasta :delete 403 (str "ee/workspace-manager/" ws-id))))))

(deftest contract-version-header-test
  (testing "GET /api/ee/workspace-manager/ carries X-Metabase-Workspaces-Version: 3 on a 200 and on the 401, and GET of a missing workspace carries it on its 404"
    (testing "on success"
      (is (= "3" (get-in (mt/user-http-request-full-response :crowberto :get 200 "ee/workspace-manager/")
                         [:headers "X-Metabase-Workspaces-Version"]))))
    (testing "on the 401 the auth wrapper answers"
      (is (= "3" (get-in (mt/client-full-response :get 401 "ee/workspace-manager/")
                         [:headers "X-Metabase-Workspaces-Version"]))))
    (testing "on an error an endpoint throws"
      (is (= "3" (get-in (mt/user-http-request-full-response :crowberto :get 404 "ee/workspace-manager/13371337")
                         [:headers "X-Metabase-Workspaces-Version"]))))))

(deftest contract-version-header-every-route-test
  (testing "every workspace-manager route sends X-Metabase-Workspaces-Version: 3 on its success status"
    (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                                :details  {}
                                                :settings {:database-enable-workspaces true}}
                   :model/Table _ {:db_id db-id :schema "public" :active true}]
      (mt/with-model-cleanup [:model/Workspace]
        (with-redefs [provisioning/dispatching-provisioner (stub-provisioner)]
          (let [version (fn [resp] (get-in resp [:headers "X-Metabase-Workspaces-Version"]))
                created (mt/user-http-request-full-response :crowberto :post 200 "ee/workspace-manager/"
                                                            {:name "Header" :database_ids [db-id]})
                ws-id   (get-in created [:body :id])]
            (testing "POST / 200"
              (is (= "3" (version created))))
            (testing "GET /:id 200"
              (is (= "3" (version (mt/user-http-request-full-response :crowberto :get 200 (str "ee/workspace-manager/" ws-id))))))
            (testing "PUT /:id 200"
              (is (= "3" (version (mt/user-http-request-full-response :crowberto :put 200 (str "ee/workspace-manager/" ws-id)
                                                                      {:name "Renamed"})))))
            (testing "GET /:id/config 200 keeps the endpoint's own headers and adds the version"
              (is (=? {"X-Metabase-Workspaces-Version" "3"
                       "Content-Type"                  "application/x-yaml"
                       "Content-Disposition"           "attachment; filename=\"config.yml\""}
                      (:headers (mt/user-http-request-full-response :crowberto :get 200
                                                                    (str "ee/workspace-manager/" ws-id "/config"))))))
            (testing "POST /:id/schemas 200"
              (is (= "3" (version (mt/user-http-request-full-response :crowberto :post 200
                                                                      (str "ee/workspace-manager/" ws-id "/schemas")
                                                                      {:database_id db-id :add ["public"]})))))
            (testing "DELETE /:id 204, an endpoint that returns nil"
              (is (= "3" (version (mt/user-http-request-full-response :crowberto :delete 204
                                                                      (str "ee/workspace-manager/" ws-id))))))))))))

(deftest contract-version-header-absent-outside-the-routes-test
  (testing "characterization: responses built outside the workspace-manager routes have no header"
    (let [version (fn [resp] (get-in resp [:headers "X-Metabase-Workspaces-Version"]))]
      (testing "the premium-feature 402"
        (mt/with-premium-features #{}
          (is (nil? (version (mt/user-http-request-full-response :crowberto :get 402 "ee/workspace-manager/"))))))
      (testing "the 404 of a path no route matches"
        (is (nil? (version (mt/user-http-request-full-response :crowberto :get 404
                                                               "ee/workspace-manager/1/no-such-route"))))))))

(deftest contract-version-header-on-thrown-errors-test
  (testing "errors a workspace-manager endpoint throws carry X-Metabase-Workspaces-Version: 3, with the status and body they had without it"
    (let [version (fn [resp] (get-in resp [:headers "X-Metabase-Workspaces-Version"]))
          get!    (fn [user status url] (mt/user-http-request-full-response user :get status url))]
      (testing "403"
        (let [resp (get! :rasta 403 "ee/workspace-manager/")]
          (is (= "You don't have permissions to do that." (:body resp)))
          (is (= "3" (version resp)))))
      (testing "400 from request validation"
        (let [resp (mt/user-http-request-full-response :crowberto :post 400 "ee/workspace-manager/" {:name 1})]
          (is (=? {:errors {:name string?}} (:body resp)))
          (is (= "3" (version resp)))))
      (testing "404 for a missing workspace"
        (let [resp (get! :crowberto 404 "ee/workspace-manager/13371337")]
          (is (= "Not found." (:body resp)))
          (is (= "3" (version resp)))))
      (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :details {:additional-options "user=parent_admin"}}
                     :model/Workspace {ws-id :id} {:name "Header errors"}
                     :model/WorkspaceDatabase _ {:workspace_id     ws-id
                                                 :database_id      db-id
                                                 :database_details {}
                                                 :output_namespace ""
                                                 :input_schemas    ["public"]
                                                 :status           :provisioned}]
        (testing "422"
          (let [resp (get! :crowberto 422 (str "ee/workspace-manager/" ws-id "/config"))]
            (is (string? (:body resp)))
            (is (= "3" (version resp)))))
        (testing "409"
          (t2/update! :model/WorkspaceDatabase :workspace_id ws-id {:status :unprovisioned})
          (let [resp (get! :crowberto 409 (str "ee/workspace-manager/" ws-id "/config"))]
            (is (= "Cannot build config while workspace has databases that are not :provisioned" (:body resp)))
            (is (= "3" (version resp))))))
      (testing "500"
        (mt/with-dynamic-fn-redefs [ws/list-workspaces (fn [] (throw (ex-info "boom" {})))]
          (let [resp (get! :crowberto 500 "ee/workspace-manager/")]
            (is (=? {:message "boom"} (:body resp)))
            (is (= "3" (version resp)))))))))

(deftest contract-version-header-error-keeps-standard-headers-test
  (testing "a thrown error of a workspace-manager route has the headers of any other thrown API error, CORS headers included, plus the version"
    (let [options  {:request-options {:headers {"origin" "http://localhost:3000"}}}
          headers  (fn [url] (:headers (mt/user-http-request-full-response :rasta :get 403 url options)))
          ws       (headers "ee/workspace-manager/")
          standard (headers "setting")
          volatile ["Date" "Last-Modified" "Set-Cookie" "X-Metabase-Workspaces-Version"]]
      (is (= "http://localhost:3000" (get standard "Access-Control-Allow-Origin")) "premise: CORS headers are sent")
      (is (= "3" (get ws "X-Metabase-Workspaces-Version")))
      (is (= (apply dissoc standard volatile) (apply dissoc ws volatile)))
      (is (contains? (set (str/split (get ws "Access-Control-Expose-Headers") #",\s*"))
                     "X-Metabase-Workspaces-Version")))))

;;; ------------------------------------------ POST /:id/schemas ------------------------------------------

(defn- recording-provisioner
  "A stub provisioner that appends each grant! and revoke! call to the atom `calls`, as `[:grant schemas]` or
  `[:revoke schemas]`. Its grant! then throws `grant-error` when that is non-nil."
  [calls grant-error]
  (reify provisioning/Provisioner
    (details [_ _ _ _]
      {:schema "mb_iso_stub" :database_details {:user "stub_user" :password "stub_pass"}})
    (init! [_ _ _ _] nil)
    (grant! [_ _ _ _ schemas]
      (swap! calls conj [:grant (vec schemas)])
      (when grant-error (throw grant-error)))
    (revoke! [_ _ _ _ schemas]
      (swap! calls conj [:revoke (vec schemas)])
      nil)
    (destroy! [_ _ _ _] nil)))

(defn- do-with-schemas-workspace!
  "Create a workspace on a Postgres Database whose only synced tables are in `public`, and call `(f ws-id db-id calls)`
  with a [[recording-provisioner]] in place. `calls` starts empty: it does not hold the create's grant."
  [f]
  (mt/with-temp [:model/Database {db-id :id} {:engine   :postgres
                                              :details  {}
                                              :settings {:database-enable-workspaces true}}
                 :model/Table _ {:db_id db-id :schema "public" :active true}]
    (mt/with-model-cleanup [:model/Workspace]
      (let [calls (atom [])]
        (with-redefs [provisioning/dispatching-provisioner (recording-provisioner calls nil)]
          (let [{ws-id :id} (mt/user-http-request :crowberto :post 200 "ee/workspace-manager/"
                                                  {:name "Schemas" :database_ids [db-id]})]
            (reset! calls [])
            (f ws-id db-id calls)))))))

(defn- input-schemas-of [ws-id]
  (t2/select-one-fn :input_schemas :model/WorkspaceDatabase :workspace_id ws-id))

(deftest change-workspace-schemas-test
  (do-with-schemas-workspace!
   (fn [ws-id db-id calls]
     (let [url (str "ee/workspace-manager/" ws-id "/schemas")]
       (mt/with-temp [:model/Table _ {:db_id db-id :schema "raw" :active true}]
         (testing "an add grants read access on each schema in it, and records the new list"
           (is (=? {:id        ws-id
                    :databases [{:database_id db-id :input_schemas ["public" "raw"] :status "provisioned"}]}
                   (mt/user-http-request :crowberto :post 200 url {:database_id db-id :add ["raw" "public"]})))
           (is (= [[:grant ["public" "raw"]]] @calls)))
         (testing "a remove revokes read access, and records the new list"
           (reset! calls [])
           (is (=? {:databases [{:input_schemas ["raw"]}]}
                   (mt/user-http-request :crowberto :post 200 url {:database_id db-id :remove ["public"]})))
           (is (= [[:revoke ["public"]]] @calls)))
         (testing "a repeated remove calls revoke again, and keeps the list"
           (reset! calls [])
           (mt/user-http-request :crowberto :post 200 url {:database_id db-id :remove ["public"]})
           (is (= [[:revoke ["public"]]] @calls))
           (is (= ["raw"] (input-schemas-of ws-id))))
         (testing "an add and a remove in one request revoke first"
           (reset! calls [])
           (is (=? {:databases [{:input_schemas ["public"]}]}
                   (mt/user-http-request :crowberto :post 200 url {:database_id db-id :add ["public"] :remove ["raw"]})))
           (is (= [[:revoke ["raw"]] [:grant ["public"]]] @calls)))
         (testing "a remove of a synced schema the list does not have still calls revoke"
           (reset! calls [])
           (is (=? {:databases [{:input_schemas ["public"]}]}
                   (mt/user-http-request :crowberto :post 200 url {:database_id db-id :remove ["raw"]})))
           (is (= [[:revoke ["raw"]]] @calls))))))))

(deftest change-workspace-schemas-refusals-test
  (do-with-schemas-workspace!
   (fn [ws-id db-id calls]
     (let [url  (str "ee/workspace-manager/" ws-id "/schemas")
           wsd  (t2/select-one :model/WorkspaceDatabase :workspace_id ws-id)
           post (fn [user status body] (mt/user-http-request user :post status url body))]
       (testing "400 for an added schema without synced tables"
         (is (= (str "No synced tables in schema(s) nope. Check the name. A schema needs at least one table, synced in "
                     "Metabase: if its tables were created since the last sync, sync the database, then retry.")
                (post :crowberto 400 {:database_id db-id :add ["nope"]}))))
       (testing "400 for an added workspace output schema, even one with an active Table row"
         (mt/with-temp [:model/Table _ {:db_id db-id :schema "mb__isolation_other_1" :active true}]
           (is (= "Workspace output schemas cannot be added: mb__isolation_other_1"
                  (post :crowberto 400 {:database_id db-id :add ["mb__isolation_other_1"]})))))
       (testing "400 for a schema both added and removed"
         (is (= "Schemas both added and removed: public"
                (post :crowberto 400 {:database_id db-id :add ["public"] :remove ["public"]}))))
       (testing "400 for a remove of the workspace's output schema"
         (is (= "Cannot remove the workspace's output schema mb_iso_stub"
                (post :crowberto 400 {:database_id db-id :remove ["mb_iso_stub"]}))))
       (testing "400 for a remove of a schema the workspace does not read and that has no synced tables, so a misspelled name fails and never reaches the warehouse"
         (is (= (str "Schemas the workspace does not read and the database has no synced tables in: nope. A remove that a "
                     "request already applied is no longer in input_schemas: leave it out of a repeat.")
                (post :crowberto 400 {:database_id db-id :remove ["nope"]}))))
       (testing "400 for a query parameter other than dry_run=true or dry_run=false, such as a misspelled dry_run"
         (doseq [query [[:dry_run "yes"] [:dry_run ""] [:dry-run "true"] [:dryRun "true"] [:DRY_RUN "true"]
                        [:other "1"] [:dry_run "true" :other "1"] [:limit "1"] [:offset "0"]]]
           (is (= "This endpoint takes one query parameter, dry_run, set to true or false. Nothing was changed."
                  (apply mt/user-http-request :crowberto :post 400 url {:database_id db-id :add ["public"]} query))
               (pr-str query))))
       (testing "400 for a body key other than database_id, add and remove, such as a dry_run key or a misspelled list"
         (doseq [extra [{:dry_run true} {:removes ["public"]}]]
           (is (= "The request contains keys or values this endpoint does not accept."
                  (post :crowberto 400 (merge {:database_id db-id :remove ["public"]} extra))))))
       (testing "with the database's workspaces setting off, an add is refused (400) and a remove still works"
         (mt/with-temp-vals-in-db :model/Database db-id {:settings {:database-enable-workspaces false}}
           (is (= "Workspaces are not enabled for this database"
                  (post :crowberto 400 {:database_id db-id :add ["public"]})))
           (mt/with-temp [:model/Table _ {:db_id db-id :schema "raw" :active true}]
             (reset! calls [])
             (is (=? {:databases [{:input_schemas ["public"]}]}
                     (post :crowberto 200 {:database_id db-id :remove ["raw"]})))
             (is (= [[:revoke ["raw"]]] @calls))
             (reset! calls []))))
       (testing "400 for every change on a router or destination database"
         (mt/with-dynamic-fn-redefs [workspace-database/database-routed? (constantly true)]
           (doseq [body [{:database_id db-id :add ["public"]} {:database_id db-id :remove ["public"]}]]
             (is (= "This database is a router or a destination of database routing, so a workspace schema change would reach the wrong database"
                    (post :crowberto 400 body))))))
       (testing "400 for a change that leaves no input schema"
         (is (= "A workspace database must keep at least one input schema"
                (post :crowberto 400 {:database_id db-id :remove ["public"]}))))
       (testing "404 for a database the workspace does not have"
         (is (= "Database not found in this workspace"
                (post :crowberto 404 {:database_id (mt/id) :add ["public"]}))))
       (testing "404 for a workspace that does not exist"
         (mt/user-http-request :crowberto :post 404 (str "ee/workspace-manager/" Integer/MAX_VALUE "/schemas")
                               {:database_id db-id :add ["public"]}))
       (testing "403 for a user who is not a superuser"
         (post :rasta 403 {:database_id db-id :remove ["public"]}))
       (testing "409 workspace_busy while the database is provisioning or deprovisioning"
         (doseq [status [:provisioning :deprovisioning]]
           (t2/update! :model/WorkspaceDatabase :id (:id wsd) {:status status})
           (is (=? {:error-code "workspace_busy"} (post :crowberto 409 {:database_id db-id :remove ["public"]})))))
       (testing "409 workspace_database_not_provisioned in any other status but provisioned"
         (doseq [status [:unprovisioned :teardown_failed :never_started]]
           (t2/update! :model/WorkspaceDatabase :id (:id wsd) {:status status})
           (is (=? {:error-code "workspace_database_not_provisioned"}
                   (post :crowberto 409 {:database_id db-id :remove ["public"]})))))
       (testing "no refusal reached the warehouse or changed the list"
         (is (= [] @calls))
         (is (= ["public"] (input-schemas-of ws-id))))
       (t2/update! :model/WorkspaceDatabase :id (:id wsd) {:status :provisioned})))))

(deftest change-workspace-schemas-warehouse-failure-test
  (testing "a failed grant changes no input_schemas, and answers with the driver's status"
    (do-with-schemas-workspace!
     (fn [ws-id db-id _calls]
       (mt/with-temp [:model/Table _ {:db_id db-id :schema "raw" :active true}]
         (let [calls (atom [])]
           (with-redefs [provisioning/dispatching-provisioner
                         (recording-provisioner calls (ex-info "Cannot grant" {:status-code 412}))]
             (is (= "Cannot grant"
                    (mt/user-http-request :crowberto :post 412 (str "ee/workspace-manager/" ws-id "/schemas")
                                          {:database_id db-id :add ["raw"]})))
             (is (= [[:grant ["raw"]]] @calls))
             (is (= ["public"] (input-schemas-of ws-id))))))))))

(deftest change-workspace-schemas-grant-failure-after-a-revoke-test
  (testing "when the revoke succeeds and the grant then fails, input_schemas drops the removed schema and adds nothing"
    ;; Committed `with-temp`: the write after the revoke uses a fresh autocommit connection, which cannot see rows
    ;; inside the default rollback-only `with-temp` transaction.
    (mt/test-helpers-set-global-values!
      (do-with-schemas-workspace!
       (fn [ws-id db-id _calls]
         (mt/with-temp [:model/Table _ {:db_id db-id :schema "raw" :active true}
                        :model/Table _ {:db_id db-id :schema "marts" :active true}]
           (let [url (str "ee/workspace-manager/" ws-id "/schemas")]
             (mt/user-http-request :crowberto :post 200 url {:database_id db-id :add ["raw"]})
             (let [calls (atom [])]
               (with-redefs [provisioning/dispatching-provisioner
                             (recording-provisioner calls (ex-info "Cannot grant" {:status-code 412}))]
                 (is (= "Cannot grant"
                        (mt/user-http-request :crowberto :post 412 url {:database_id db-id
                                                                        :add         ["marts"]
                                                                        :remove      ["raw"]})))
                 (is (= [[:revoke ["raw"]] [:grant ["marts"]]] @calls))
                 (is (= ["public"] (input-schemas-of ws-id)))))
             (mt/user-http-request :crowberto :delete 204 (str "ee/workspace-manager/" ws-id)))))))))

(deftest change-workspace-schemas-dry-run-test
  (do-with-schemas-workspace!
   (fn [ws-id db-id calls]
     (let [url  (str "ee/workspace-manager/" ws-id "/schemas")
           wsd  (t2/select-one :model/WorkspaceDatabase :workspace_id ws-id)
           post (fn [status body query] (apply mt/user-http-request :crowberto :post status url body query))
           dry  [:dry_run "true"]]
       (mt/with-temp [:model/Table _ {:db_id db-id :schema "raw" :active true}]
         (mt/with-dynamic-fn-redefs [provisioning/do-with-workspace-database-lock-or-busy
                                     (fn [& _] (throw (ex-info "a dry run took the lock" {})))]
           (testing "a dry run answers with the workspace as the change would leave it, and changes nothing"
             (is (=? {:id        ws-id
                      :databases [{:database_id db-id :input_schemas ["raw"]}]}
                     (post 200 {:database_id db-id :add ["raw"] :remove ["public"]} dry)))
             (is (= [] @calls) "no warehouse call")
             (is (= ["public"] (input-schemas-of ws-id)) "the row is unchanged"))
           (testing "a dry run refuses as the real request does"
             (is (= "A workspace database must keep at least one input schema"
                    (post 400 {:database_id db-id :remove ["public"]} dry)))
             (is (re-find #"^Schemas the workspace does not read"
                          (post 400 {:database_id db-id :remove ["nope"]} dry)))
             (mt/with-temp-vals-in-db :model/Database db-id {:settings {:database-enable-workspaces false}}
               (is (= "Workspaces are not enabled for this database"
                      (post 400 {:database_id db-id :add ["raw"]} dry))))
             (is (= "Database not found in this workspace"
                    (post 404 {:database_id (mt/id) :add ["raw"]} dry)))
             (doseq [[status error-code] [[:provisioning "workspace_busy"]
                                          [:unprovisioned "workspace_database_not_provisioned"]]]
               (t2/update! :model/WorkspaceDatabase :id (:id wsd) {:status status})
               (is (=? {:error-code error-code}
                       (post 409 {:database_id db-id :add ["raw"]} dry))))
             (t2/update! :model/WorkspaceDatabase :id (:id wsd) {:status :provisioned})
             (is (= [] @calls))
             (is (= ["public"] (input-schemas-of ws-id)))))
         (testing "dry_run=false makes the change"
           (is (=? {:databases [{:input_schemas ["public" "raw"]}]}
                   (post 200 {:database_id db-id :add ["raw"]} [:dry_run "false"])))
           (is (= [[:grant ["raw"]]] @calls))
           (is (= ["public" "raw"] (input-schemas-of ws-id)))))))))
