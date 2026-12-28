(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:synchronized create-and-delete-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}     {}
                   :model/Table    {from-id :id}   {:db_id db-id :name "finches"}
                   :model/Table    {to-id :id}     {:db_id db-id :name "feature_finches"}
                   :model/Table    {other-id :id}  {:db_id db-id :name "wrens"}
                   :model/Table    {second-id :id} {:db_id db-id :name "feature_wrens"}]
      (mdb/with-worktree-scope worktree-id
        (let [create!              table-remapping/create-remote-sync-table-remappings!
              [{remapping-id :id}] (create! [{:from_table_id from-id
                                              :to_table_id   to-id
                                              :creator_id    (mt/user->id :crowberto)}])]
          (is (=? {:from_table_id from-id :to_table_id to-id :creator_id (mt/user->id :crowberto)}
                  (t2/select-one :model/RemoteSyncTableRemapping :id remapping-id)))
          (testing "a table is in one remapping of a worktree"
            (doseq [rows [[{:from_table_id from-id :to_table_id other-id}]
                          [{:from_table_id other-id :to_table_id to-id}]
                          [{:from_table_id to-id :to_table_id other-id}]
                          [{:from_table_id other-id :to_table_id from-id}]
                          [{:from_table_id other-id :to_table_id second-id}
                           {:from_table_id second-id :to_table_id other-id}]]]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                    (create! rows)))))
          (testing "the default worktree doesn't have the remapping"
            (mdb/with-default-worktree-scope
              (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))))
          (testing "a delete in another worktree keeps the remapping"
            (mdb/with-default-worktree-scope
              (table-remapping/delete-remote-sync-table-remappings! [remapping-id]))
            (is (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))
          (table-remapping/delete-remote-sync-table-remappings! [remapping-id])
          (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))
          (is (= #{from-id to-id} (t2/select-pks-set :model/Table :id [:in [from-id to-id]]))))))))

(deftest ^:synchronized refused-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}   {}
                   :model/Table    {from-id :id} {:db_id db-id :name "finches"}
                   :model/Table    {to-id :id}   {:db_id db-id :name "feature_finches"}]
      (testing "in the main app"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be remapped in the main app"
                              (table-remapping/create-remote-sync-table-remappings!
                               [{:from_table_id from-id :to_table_id to-id}]))))
      (testing "a table that replaces itself"
        (mdb/with-worktree-scope worktree-id
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't replace itself"
                                (table-remapping/create-remote-sync-table-remappings!
                                 [{:from_table_id from-id :to_table_id from-id}]))))))))

(deftest ^:synchronized unique-keys-test
  (testing "the database refuses a second remapping of a worktree with the same original, or the same replacement"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}    {}
                     :model/Table    {from-id :id}  {:db_id db-id :name "finches"}
                     :model/Table    {to-id :id}    {:db_id db-id :name "feature_finches"}
                     :model/Table    {other-id :id} {:db_id db-id :name "wrens"}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/RemoteSyncTableRemapping _ {:from_table_id from-id :to_table_id to-id}]
            (doseq [row [{:from_table_id from-id :to_table_id other-id}
                         {:from_table_id other-id :to_table_id to-id}]]
              (is (thrown? Exception (t2/insert! :model/RemoteSyncTableRemapping row))))
            (is (= 1 (t2/count :model/RemoteSyncTableRemapping)))))))))

(deftest ^:synchronized write-function-statement-counts-do-not-grow-with-rows-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mt/with-model-cleanup [:model/Table]
        (mdb/with-worktree-scope worktree-id
          (let [create! (fn [n]
                          (let [table-ids (t2/insert-returning-pks!
                                           :model/Table
                                           (for [_ (range (* 2 n))]
                                             {:db_id db-id :name (mt/random-name) :active true}))]
                            #(table-remapping/create-remote-sync-table-remappings!
                              (for [[from-id to-id] (partition 2 table-ids)]
                                {:from_table_id from-id :to_table_id to-id}))))
                delete! (fn [n]
                          (let [ids (mapv :id ((create! n)))]
                            #(table-remapping/delete-remote-sync-table-remappings! ids)))
                counted (fn [write! n] (events.tu/statement-count! (write! n)))]
            (testing "create"
              (counted create! 1)
              (is (= (counted create! 2) (counted create! 6))))
            (testing "delete"
              (counted delete! 1)
              (is (= (counted delete! 2) (counted delete! 6))))))))))
