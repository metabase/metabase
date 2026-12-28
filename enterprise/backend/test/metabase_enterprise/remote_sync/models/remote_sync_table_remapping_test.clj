(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- remapping
  "A row that replaces the table `public`.`from-name` of the Database with `db-id` with the table `dev`.`to-name`."
  [db-id from-name to-name]
  {:database_id db-id :from_schema "public" :from_table_name from-name :to_schema "dev" :to_table_name to-name})

(deftest ^:synchronized create-and-delete-test
  (worktree.tu/with-worktree [worktree-id]
    (worktree.tu/with-worktree [other-worktree-id]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (mdb/with-worktree-scope worktree-id
          (let [create!              table-remapping/create-remote-sync-table-remappings!
                [{remapping-id :id}] (create! [(assoc (remapping db-id "finches" "feature_finches")
                                                      :creator_id (mt/user->id :crowberto))])]
            (is (=? (assoc (remapping db-id "finches" "feature_finches") :creator_id (mt/user->id :crowberto))
                    (t2/select-one :model/RemoteSyncTableRemapping :id remapping-id)))
            (testing "no Table is created"
              (is (not (t2/exists? :model/Table :db_id db-id))))
            (testing "a table is in one remapping of a worktree"
              (doseq [rows [[(remapping db-id "finches" "feature_wrens")]
                            [(remapping db-id "wrens" "feature_finches")]
                            [(assoc (remapping db-id "wrens" "feature_wrens")
                                    :from_schema "dev" :from_table_name "feature_finches")]
                            [(assoc (remapping db-id "wrens" "feature_wrens")
                                    :to_schema "public" :to_table_name "finches")]
                            [(remapping db-id "wrens" "feature_wrens")
                             (remapping db-id "robins" "feature_wrens")]]]
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                      (create! rows)))))
            (testing "a table with another schema, or of another Database, is another table"
              (mt/with-temp [:model/Database {other-db-id :id} {}]
                (is (=? [{:id pos-int?} {:id pos-int?}]
                        (create! [(assoc (remapping db-id "finches" "main_finches") :from_schema "main")
                                  (remapping other-db-id "finches" "feature_finches")])))))
            (testing "another worktree can replace the same original, but not with the same replacement"
              (mdb/with-worktree-scope other-worktree-id
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                      (create! [(remapping db-id "finches" "feature_finches")])))
                (is (=? [{:id pos-int?}] (create! [(remapping db-id "finches" "other_finches")])))))
            (testing "the default worktree doesn't have the remapping"
              (mdb/with-default-worktree-scope
                (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))))
            (testing "a delete in another worktree keeps the remapping"
              (mdb/with-default-worktree-scope
                (table-remapping/delete-remote-sync-table-remappings! [remapping-id]))
              (is (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))
            (table-remapping/delete-remote-sync-table-remappings! [remapping-id])
            (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))))))))

(deftest ^:synchronized no-remappings-test
  (is (= [] (table-remapping/create-remote-sync-table-remappings! []))))

(deftest ^:synchronized refused-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (testing "in the main app"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be remapped in the main app"
                              (table-remapping/create-remote-sync-table-remappings!
                               [(remapping db-id "finches" "feature_finches")]))))
      (testing "a table that replaces itself"
        (mdb/with-worktree-scope worktree-id
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't replace itself"
                                (table-remapping/create-remote-sync-table-remappings!
                                 [(assoc (remapping db-id "finches" "finches") :to_schema "public")]))))))))

(deftest ^:synchronized unique-keys-test
  (testing "the database refuses a second remapping of a worktree with the same original, and a second remapping of any
            worktree with the same replacement"
    (worktree.tu/with-worktree [worktree-id]
      (worktree.tu/with-worktree [other-worktree-id]
        (mt/with-temp [:model/Database {db-id :id} {}]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/RemoteSyncTableRemapping _ (remapping db-id "finches" "feature_finches")]
              (doseq [row [(remapping db-id "finches" "feature_wrens")
                           (remapping db-id "wrens" "feature_finches")]]
                ;; in a transaction of its own, since a refused statement ends a PostgreSQL transaction
                (is (thrown? Exception (t2/with-transaction [_conn]
                                         (t2/insert! :model/RemoteSyncTableRemapping row)))))
              (is (= 1 (t2/count :model/RemoteSyncTableRemapping)))
              (mdb/with-worktree-scope other-worktree-id
                (is (thrown? Exception (t2/with-transaction [_conn]
                                         (t2/insert! :model/RemoteSyncTableRemapping
                                                     (remapping db-id "wrens" "feature_finches")))))))))))))

(deftest ^:synchronized write-function-statement-counts-do-not-grow-with-rows-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [create! (fn [n]
                        #(table-remapping/create-remote-sync-table-remappings!
                          (for [_ (range n)]
                            (remapping db-id (mt/random-name) (mt/random-name)))))
              delete! (fn [n]
                        (let [ids (mapv :id ((create! n)))]
                          #(table-remapping/delete-remote-sync-table-remappings! ids)))
              counted (fn [write! n] (events.tu/statement-count! (write! n)))]
          (testing "create"
            (counted create! 1)
            (is (= (counted create! 2) (counted create! 6))))
          (testing "delete"
            (counted delete! 1)
            (is (= (counted delete! 2) (counted delete! 6)))))))))
