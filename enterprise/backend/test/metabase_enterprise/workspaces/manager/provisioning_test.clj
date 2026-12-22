(ns metabase-enterprise.workspaces.manager.provisioning-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.manager.provisioning :as provisioning]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.test :as mt]
   [metabase.test.util.thread-local :as tu.thread-local]
   [toucan2.core :as t2]))

(deftest failed-deprovision-stays-provisioned-test
  (testing "When the driver's `destroy!` step throws (e.g. the schema is gone but the user delete fails), the row stays
            `:provisioned`"
    ;; Disable the rollback-only tx wrap that `metabase.test.redefs` adds around `with-temp`: the write of the status
    ;; must survive the rollback of the lock's transaction, so it runs on a connection that cannot see the wrap's rows.
    (binding [tu.thread-local/*thread-local* false]
      (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :details {}}
                     :model/Workspace {ws-id :id} {:name       "tear-down"
                                                   :creator_id (mt/user->id :crowberto)}
                     :model/WorkspaceDatabase {wsd-id :id} {:workspace_id     ws-id
                                                            :database_id      db-id
                                                            :input_schemas    ["public"]
                                                            :database_details {}
                                                            :output_namespace "ws_alice"
                                                            :status           :deprovisioning}]
        ;; Provisioner that fails on destroy! to simulate partial warehouse teardown
        ;; (e.g. the schema is dropped, and the user delete throws).
        (let [failing-provisioner (reify provisioning/Provisioner
                                    (details  [_ _ _ _]     (throw (ex-info "not used" {})))
                                    (init!    [_ _ _ _]     (throw (ex-info "not used" {})))
                                    (grant!   [_ _ _ _ _]   (throw (ex-info "not used" {})))
                                    (revoke! [_ _ _ _ _] nil)
                                    (destroy! [_ _ _ _]     (throw (ex-info "warehouse teardown blew up" {}))))]
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"warehouse teardown blew up"
               (provisioning/deprovision-workspace-database! wsd-id failing-provisioner))
              "deprovision rethrows the destroy failure so the caller knows"))
        (is (= :provisioned (:status (t2/select-one :model/WorkspaceDatabase :id wsd-id)))
            "current rollback semantic: failed deprovision flips status back to :provisioned")))))

(deftest failed-teardown-leaves-the-worktrees-remappings-test
  (testing "When `destroy!` throws, `teardown-workspace-database!` marks the row, and leaves the remappings, which
            belong to the worktree that uses the workspace"
    ;; Disable the rollback-only tx wrap, as in the deprovision test above: the mark is written on a fresh connection.
    (binding [tu.thread-local/*thread-local* false]
      (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :details {}}
                     :model/Workspace {ws-id :id} {:name       "tear-down"
                                                   :creator_id (mt/user->id :crowberto)}
                     :model/WorkspaceDatabase {wsd-id :id} {:workspace_id     ws-id
                                                            :database_id      db-id
                                                            :input_schemas    ["public"]
                                                            :database_details {:user "u"}
                                                            :output_namespace "ws_alice"
                                                            :status           :provisioned}]
        (try
          (ws.table-remapping/add-mapping!
           db-id {:schema "public" :table "orders"} {:schema "ws_alice" :table "orders_copy"})
          (let [failing-provisioner (reify provisioning/Provisioner
                                      (details  [_ _ _ _]   (throw (ex-info "not used" {})))
                                      (init!    [_ _ _ _]   (throw (ex-info "not used" {})))
                                      (grant!   [_ _ _ _ _] (throw (ex-info "not used" {})))
                                      (revoke!  [_ _ _ _ _] nil)
                                      (destroy! [_ _ _ _]   (throw (ex-info "warehouse teardown blew up" {}))))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"warehouse teardown blew up"
                                  (provisioning/teardown-workspace-database! {:id wsd-id} failing-provisioner))))
          (is (= #{"ws_alice"} (t2/select-fn-set :to_schema :model/TableRemapping :database_id db-id)))
          (is (= :teardown_failed (:status (t2/select-one :model/WorkspaceDatabase :id wsd-id))))
          (finally
            (ws.table-remapping/clear-mappings-for-db! db-id)))))))
