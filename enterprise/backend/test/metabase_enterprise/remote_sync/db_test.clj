(ns metabase-enterprise.remote-sync.db-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]))

(deftest ^:synchronized reads-over-partitions-test
  (let [user-ids [(mt/user->id :rasta) (mt/user->id :crowberto) (mt/user->id :lucky)]]
    (testing "a map from partitions"
      (is (= (set user-ids)
             (set (keys (remote-sync.db/users-by-id user-ids)))
             (set (keys (mt/with-partition-size 2 (remote-sync.db/users-by-id user-ids))))))))
  (mt/with-temp [:model/Collection {coll1 :id :as c1} {}
                 :model/Collection {coll2 :id :as c2} {}
                 :model/Collection {coll3 :id :as c3} {}]
    (testing "a set from partitions"
      (let [eids (mapv :entity_id [c1 c2 c3])]
        (is (= (remote-sync.db/built-in-entity-ids :model/Collection eids)
               (mt/with-partition-size 2 (remote-sync.db/built-in-entity-ids :model/Collection eids))))))
    (testing "rows from partitions"
      (is (= #{coll1 coll2 coll3}
             (set (map :id (mt/with-partition-size 2 (remote-sync.db/rows-not-built-in :model/Collection [coll1 coll2 coll3]))))))))
  (testing "an exists? over partitions"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}   {}
                     :model/Table    {from-id :id} {:db_id db-id}
                     :model/Table    {to-id :id}   {:db_id db-id}
                     :model/Table    {other :id}   {:db_id db-id}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/RemoteSyncTableRemapping _ {:from_table_id from-id :to_table_id to-id}]
            (doseq [[expected table-ids] [[true [other other to-id]] [false [other other other]]]]
              (is (= expected
                     (remote-sync.db/table-remapping-exists? table-ids)
                     (mt/with-partition-size 2 (remote-sync.db/table-remapping-exists? table-ids)))))))))))
