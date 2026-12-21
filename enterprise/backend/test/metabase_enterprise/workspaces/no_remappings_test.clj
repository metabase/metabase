(ns metabase-enterprise.workspaces.no-remappings-test
  "In the default worktree, which never has a table remapping, the workspace hooks must cost no app-DB statements: they
  run on every query and every transform of every EE instance."
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.query-processor.middleware :as ws.middleware]
   [metabase-enterprise.workspaces.remapping.core :as ws.remapping]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.test :as mt]
   [metabase.workspaces.table-remapping :as oss.table-remapping]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(defn- call-count
  "The number of app-DB statements `thunk` makes."
  [thunk]
  (t2/with-call-count [n]
    (thunk)
    (n)))

(deftest qp-run-costs-no-remapping-statements-test
  (testing "a query makes the same app-DB statements as one with remapping suppressed"
    (doseq [[kind query] {:mbql   (let [mp (mt/metadata-provider)]
                                    (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                                        (lib/aggregate (lib/count))))
                          :native (mt/native-query {:query "SELECT 1"})}]
      (testing kind
        (qp/process-query query)
        (is (= (call-count #(binding [ws.remapping/*skip-remapping?* true]
                              (qp/process-query query)))
               (call-count #(qp/process-query query))))))))

(deftest qp-hooks-cost-no-statements-test
  (let [db-id (mt/id)]
    (testing "Phase 1"
      (is (zero? (call-count #(ws.middleware/apply-workspace-remapping {:database db-id})))))
    (testing "Phase 2"
      (is (zero? (call-count #((ws.middleware/apply-workspace-sql-remapping (fn [_query _rff] :ok))
                               {:database db-id :qp/compiled {:query "SELECT 1"}}
                               identity)))))))

(deftest name-hooks-cost-no-statements-test
  (let [db-id (mt/id)
        spec  {:schema "PUBLIC" :name "VENUES"}]
    (is (zero? (call-count
                #(do
                   (oss.table-remapping/workspace-remap-schema+name db-id spec)
                   (oss.table-remapping/canonical-schema+name db-id spec)))))))
