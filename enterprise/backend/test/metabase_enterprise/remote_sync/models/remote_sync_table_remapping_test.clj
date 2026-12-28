(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:synchronized create-and-delete-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}    {}
                   :model/Table    {from-id :id}  {:db_id db-id}
                   :model/Table    {to-id :id}    {:db_id db-id}
                   :model/Table    {other-id :id} {:db_id db-id}]
      (mdb/with-worktree-scope worktree-id
        (let [{remapping-id :id} (table-remapping/create-remote-sync-table-remapping!
                                  {:from_table_id from-id :to_table_id to-id :creator_id (mt/user->id :crowberto)})]
          (is (=? {:from_table_id from-id :to_table_id to-id :creator_id (mt/user->id :crowberto)}
                  (t2/select-one :model/RemoteSyncTableRemapping :id remapping-id)))
          (testing "a table is in one remapping of a worktree"
            (doseq [remapping [{:from_table_id from-id :to_table_id other-id}
                               {:from_table_id other-id :to_table_id to-id}
                               {:from_table_id to-id :to_table_id other-id}
                               {:from_table_id other-id :to_table_id from-id}]]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                    (table-remapping/create-remote-sync-table-remapping! remapping)))))
          (testing "the default worktree doesn't have the remapping"
            (mdb/with-default-worktree-scope
              (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))))
          (testing "a delete in another worktree keeps the remapping"
            (mdb/with-default-worktree-scope
              (table-remapping/delete-remote-sync-table-remapping! remapping-id))
            (is (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))
          (table-remapping/delete-remote-sync-table-remapping! remapping-id)
          (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))
          (is (= #{from-id to-id} (t2/select-pks-set :model/Table :id [:in [from-id to-id]]))))))))

(deftest ^:synchronized refused-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}   {}
                   :model/Table    {from-id :id} {:db_id db-id}
                   :model/Table    {to-id :id}   {:db_id db-id}]
      (testing "in the main app"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be remapped in the main app"
                              (table-remapping/create-remote-sync-table-remapping!
                               {:from_table_id from-id :to_table_id to-id}))))
      (testing "a table that replaces itself"
        (mdb/with-worktree-scope worktree-id
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't replace itself"
                                (table-remapping/create-remote-sync-table-remapping!
                                 {:from_table_id from-id :to_table_id from-id}))))))))
