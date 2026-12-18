(ns metabase-enterprise.workspaces.provisioning-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.provisioning :as provisioning]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.test :as mt]
   [metabase.test.util.thread-local :as tu.thread-local]
   [toucan2.core :as t2]))

(deftest deprovision-clears-rows-even-when-destroy-throws-test
  (testing "When the driver's `destroy!` step throws (e.g. the schema is gone but the user delete fails),
            `deprovision-workspace-database!` must still clear the workspace's `TableRemapping`
            rows. Without that, future queries against canonical tables on this DB rewrite to
            an isolation schema that no longer exists on the warehouse and 500 in the QP. The
            warehouse-side leak (orphan user or schema) is acceptable -- app-DB state must match
            the deprovision intent so the workspace stops routing queries."
    ;; Disable the rollback-only tx wrap that `metabase.test.redefs` adds around `with-temp`.
    ;; `deprovision-workspace-database!` rebinds `*current-connectable*` to nil for the
    ;; `TableRemapping` cleanup so the DELETE survives a `with-cluster-lock` rollback when
    ;; `destroy!` throws. Under the rollback-only wrap, that fresh connection can't see
    ;; the fixture rows -- they live only inside the wrap's open transaction. Real
    ;; production callers persist `TableRemapping` rows before deprovision runs.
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
        (ws.table-remapping/add-mapping!
         db-id {:schema "public" :table "orders"} {:schema "ws_alice" :table "orders_copy"})
        (ws.table-remapping/add-mapping!
         db-id {:schema "public" :table "products"} {:schema "ws_alice" :table "products_copy"})
        (is (= 2 (count (ws.table-remapping/all-mappings-for-db db-id)))
            "fixture: two remap rows registered before deprovision")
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
        (is (zero? (count (ws.table-remapping/all-mappings-for-db db-id)))
            "remap rows must be cleared even when destroy! threw -- otherwise canonical-table queries 500")
        (is (= :provisioned (:status (t2/select-one :model/WorkspaceDatabase :id wsd-id)))
            "current rollback semantic: failed deprovision flips status back to :provisioned")))))

(deftest teardown-clears-rows-of-its-schema-even-when-destroy-throws-test
  (testing "When `destroy!` throws, `teardown-workspace-database!` still deletes the remap rows into the workspace's
            schema, and keeps the rows into another schema"
    ;; Disable the rollback-only tx wrap, as in the deprovision test above: the cleanup runs on a fresh connection.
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
          (ws.table-remapping/add-mapping!
           db-id {:schema "public" :table "products"} {:schema "ws_bob" :table "products_copy"})
          (let [failing-provisioner (reify provisioning/Provisioner
                                      (details  [_ _ _ _]   (throw (ex-info "not used" {})))
                                      (init!    [_ _ _ _]   (throw (ex-info "not used" {})))
                                      (grant!   [_ _ _ _ _] (throw (ex-info "not used" {})))
                                      (revoke!  [_ _ _ _ _] nil)
                                      (destroy! [_ _ _ _]   (throw (ex-info "warehouse teardown blew up" {}))))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"warehouse teardown blew up"
                                  (provisioning/teardown-workspace-database! {:id wsd-id} failing-provisioner))))
          (is (= #{"ws_bob"} (set (map :schema (vals (ws.table-remapping/all-mappings-for-db db-id))))))
          (is (= :teardown_failed (:status (t2/select-one :model/WorkspaceDatabase :id wsd-id))))
          (finally
            (ws.table-remapping/clear-mappings-for-db! db-id)))))))
