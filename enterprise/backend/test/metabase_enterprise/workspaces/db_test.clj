(ns metabase-enterprise.workspaces.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.db :as ws.db]
   [metabase.test :as mt]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouse-schema.models.table :as table]))

(deftest ^:synchronized reads-over-partitions-test
  (mt/with-temp [:model/Database          {db1 :id} {}
                 :model/Database          {db2 :id} {}
                 :model/Database          {db3 :id} {}
                 :model/Workspace         {ws1 :id} {}
                 :model/Workspace         {ws2 :id} {}
                 :model/Workspace         {ws3 :id} {}
                 :model/WorkspaceDatabase _         {:workspace_id ws3 :database_id db1}
                 :model/WorkspaceDatabase _         {:workspace_id ws1 :database_id db2 :status :provisioned}
                 :model/WorkspaceDatabase _         {:workspace_id ws2 :database_id db3 :status :provisioned}]
    (testing "the lowest id over partitions"
      (is (= (min db2 db3)
             (ws.db/database-id-with-active-workspace-databases [db3 db1 db2])
             (mt/with-partition-size 2 (ws.db/database-id-with-active-workspace-databases [db3 db1 db2])))))
    (testing "rows ordered by id over partitions"
      (is (= (mapv :id (ws.db/workspace-databases-of-workspaces [ws3 ws1 ws2]))
             (mapv :id (mt/with-partition-size 2 (ws.db/workspace-databases-of-workspaces [ws3 ws1 ws2]))))))
    (testing "a map from partitions"
      (is (= #{db1 db2 db3}
             (set (keys (mt/with-partition-size 2 (ws.db/database-id->database [db1 db2 db3])))))))))

(deftest ^:synchronized copy-reads-over-partitions-test
  (mt/with-temp [:model/Database {db :id} {}
                 :model/Table    {t1 :id} {:db_id db, :name "T1"}
                 :model/Table    {t2 :id} {:db_id db, :name "T2"}
                 :model/Table    {t3 :id} {:db_id db, :name "T3"}
                 :model/Field    {f1 :id} {:table_id t1, :name "F"}
                 :model/Field    {f2 :id} {:table_id t2, :name "F"}
                 :model/Field    {f3 :id} {:table_id t3, :name "F"}
                 :model/Field    {x1 :id} {:table_id t1, :name "X"}
                 :model/Field    {x2 :id} {:table_id t2, :name "X"}
                 :model/Field    {x3 :id} {:table_id t3, :name "X"}]
    ;; the copies of two worktrees; `remapping_worktree_id` has no foreign key
    (let [other 99]
      (table/set-copy-links! [{:id t2, :remapping_worktree_id 1, :remapping_target_table_id t1}
                              {:id t3, :remapping_worktree_id other, :remapping_target_table_id t1}])
      (field/set-copy-links! [{:id x2, :remapping_worktree_id 1, :remapping_target_field_id f1}
                              {:id f2, :remapping_worktree_id 1, :remapping_target_field_id nil}
                              {:id x3, :remapping_worktree_id other, :remapping_target_field_id f1}
                              {:id f3, :remapping_worktree_id other, :remapping_target_field_id nil}])
      (testing "the Fields of Tables over partitions"
        (is (= #{f1 f2 f3 x1 x2 x3}
               (into #{} (map :id) (ws.db/stored-fields-of-tables [t1 t2 t3]))
               (into #{} (map :id) (mt/with-partition-size 2 (ws.db/stored-fields-of-tables [t1 t2 t3]))))))
      (testing "the Fields of copies over partitions"
        (is (= #{[x3 f1 other]}
               (into #{} (map (juxt :id :remapping_target_field_id :remapping_worktree_id))
                     (ws.db/copy-fields #{f1 f2 x1} other))
               (into #{} (map (juxt :id :remapping_target_field_id :remapping_worktree_id))
                     (mt/with-partition-size 2 (ws.db/copy-fields #{f1 f2 x1} other)))))
        (is (= [x2] (map :id (ws.db/copy-fields #{f1} 1)))))
      (testing "the worktree of each Table of a copy, over partitions"
        (is (= {t2 1, t3 other}
               (ws.db/copy-worktree-ids [t1 t2 t3])
               (mt/with-partition-size 2 (ws.db/copy-worktree-ids [t1 t2 t3]))))))))
