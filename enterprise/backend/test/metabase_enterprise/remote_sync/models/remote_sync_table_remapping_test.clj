(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2])
  (:import
   (java.util.concurrent CyclicBarrier TimeUnit)))

(set! *warn-on-reflection* true)

(defn- remapping
  "A row that replaces the table `public`.`from-name` of the Database with `db-id` with the table
  `mb__isolation__dev`.`to-name`."
  [db-id from-name to-name]
  {:database_id db-id :from_schema "public" :from_table_name from-name :to_schema "mb__isolation__dev" :to_table_name to-name})

(deftest ^:synchronized create-and-delete-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [row                  (assoc (remapping db-id "tickets" "feature_tickets")
                                          :creator_id (mt/user->id :crowberto))
              [{remapping-id :id}] (table-remapping/create-remote-sync-table-remappings! [row])]
          (is (=? row (t2/select-one :model/RemoteSyncTableRemapping :id remapping-id)))
          (testing "no Table is created"
            (is (not (t2/exists? :model/Table :db_id db-id))))
          (testing "the default worktree doesn't have the remapping"
            (mdb/with-default-worktree-scope
              (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))))
          (testing "a delete in another worktree keeps the remapping"
            (mdb/with-default-worktree-scope
              (table-remapping/delete-remote-sync-table-remappings! [remapping-id]))
            (is (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))
          (testing "a delete in its worktree deletes the remapping"
            (table-remapping/delete-remote-sync-table-remappings! [remapping-id])
            (is (not (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id)))))))))

(deftest ^:synchronized one-remapping-per-table-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [create! table-remapping/create-remote-sync-table-remappings!]
          (create! [(remapping db-id "tickets" "feature_tickets")])
          (testing "a table is in one remapping of a worktree"
            (doseq [rows [[(remapping db-id "tickets" "feature_tasks")]
                          [(remapping db-id "tasks" "feature_tickets")]
                          [(assoc (remapping db-id "tasks" "feature_tasks")
                                  :from_schema "mb__isolation__dev" :from_table_name "feature_tickets")]
                          [(assoc (remapping db-id "tasks" "feature_tasks")
                                  :to_schema "public" :to_table_name "tickets")]
                          [(remapping db-id "tasks" "feature_tasks")
                           (remapping db-id "labels" "feature_tasks")]]]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                    (create! rows)))))
          (testing "a table with another schema, or of another Database, is another table"
            (mt/with-temp [:model/Database {other-db-id :id} {}]
              (is (=? [{:id pos-int?} {:id pos-int?}]
                      (create! [(assoc (remapping db-id "tickets" "main_tickets") :from_schema "main")
                                (remapping other-db-id "tickets" "feature_tickets")]))))))))))

(deftest ^:synchronized remappings-of-two-worktrees-test
  (worktree.tu/with-worktree [worktree-id]
    (worktree.tu/with-worktree [other-worktree-id]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [create! table-remapping/create-remote-sync-table-remappings!]
          (mdb/with-worktree-scope worktree-id
            (create! [(remapping db-id "tickets" "feature_tickets")]))
          (mdb/with-worktree-scope other-worktree-id
            (testing "another worktree can't use the same replacement"
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                    (create! [(remapping db-id "tickets" "feature_tickets")]))))
            (testing "another worktree can replace the same original"
              (is (=? [{:id pos-int?}] (create! [(remapping db-id "tickets" "other_tickets")]))))))))))

(deftest ^:synchronized no-remappings-test
  (is (= [] (table-remapping/create-remote-sync-table-remappings! []))))

(deftest ^:synchronized refused-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (testing "in the main app"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be remapped in the main app"
                              (table-remapping/create-remote-sync-table-remappings!
                               [(remapping db-id "tickets" "feature_tickets")]))))
      (mdb/with-worktree-scope worktree-id
        (testing "a table that replaces itself"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't replace itself"
                                (table-remapping/create-remote-sync-table-remappings!
                                 [(assoc (remapping db-id "tickets" "tickets") :from_schema "mb__isolation__dev")]))))
        (testing "a replacement in a schema that sync does not leave out"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"must be in a schema that sync leaves out"
                                (table-remapping/create-remote-sync-table-remappings!
                                 [(assoc (remapping db-id "tickets" "feature_tickets") :to_schema "public")]))))
        (testing "an original in a schema that sync leaves out, which could be the replacement of another worktree"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"original table can't be in a schema that sync leaves out"
                                (table-remapping/create-remote-sync-table-remappings!
                                 [(assoc (remapping db-id "tickets" "feature_tickets")
                                         :from_schema "mb__isolation__other")]))))))))

(deftest ^:synchronized refused-update-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [[{remapping-id :id}] (table-remapping/create-remote-sync-table-remappings!
                                    [(remapping db-id "tickets" "feature_tickets")])]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be changed"
                                (t2/update! :model/RemoteSyncTableRemapping :id remapping-id
                                            {:to_table_name "feature_tasks"})))
          (is (= "feature_tickets"
                 (t2/select-one-fn :to_table_name :model/RemoteSyncTableRemapping :id remapping-id))))))))

(deftest ^:synchronized unique-keys-test
  (testing "the database refuses a second remapping of a worktree with the same original, and a second remapping of any
            worktree with the same replacement"
    (worktree.tu/with-worktree [worktree-id]
      (worktree.tu/with-worktree [other-worktree-id]
        (mt/with-temp [:model/Database {db-id :id} {}]
          (mdb/with-worktree-scope worktree-id
            (mt/with-temp [:model/RemoteSyncTableRemapping _ (remapping db-id "tickets" "feature_tickets")]
              (doseq [row [(remapping db-id "tickets" "feature_tasks")
                           (remapping db-id "tasks" "feature_tickets")]]
                ;; in a transaction of its own, since a refused statement ends a PostgreSQL transaction
                (is (thrown? Exception (t2/with-transaction [_conn]
                                         (t2/insert! :model/RemoteSyncTableRemapping row)))))
              (is (= 1 (t2/count :model/RemoteSyncTableRemapping)))
              (mdb/with-worktree-scope other-worktree-id
                (is (thrown? Exception (t2/with-transaction [_conn]
                                         (t2/insert! :model/RemoteSyncTableRemapping
                                                     (remapping db-id "tasks" "feature_tickets")))))))))))))

(deftest ^:synchronized names-that-differ-in-letter-case-test
  (testing "tables whose names differ only in letter case are different tables, on every application database"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (mdb/with-worktree-scope worktree-id
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")])
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "Tickets" "feature_Tickets")
                                                                 (remapping db-id "TICKETS" "feature_TICKETS")])
          (is (= #{"tickets" "Tickets" "TICKETS"}
                 (t2/select-fn-set :from_table_name :model/RemoteSyncTableRemapping :database_id db-id))))))))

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

(deftest ^:synchronized original-without-schema-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [without-schema #(assoc (remapping db-id "tickets" %) :from_schema nil)]
          (is (=? [{:from_schema nil}]
                  (table-remapping/create-remote-sync-table-remappings! [(without-schema "feature_tickets")])))
          (testing "an original without a schema is in one remapping of a worktree"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be in two remappings"
                                  (table-remapping/create-remote-sync-table-remappings!
                                   [(without-schema "feature_tasks")])))
            (is (= #{"feature_tickets"}
                   (t2/select-fn-set :to_table_name :model/RemoteSyncTableRemapping :database_id db-id)))))))))

(deftest ^:synchronized remapping-outlives-its-creator-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/User     {user-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (table-remapping/create-remote-sync-table-remappings!
         [(assoc (remapping db-id "tickets" "feature_tickets") :creator_id user-id)])
        (t2/delete! :model/User :id user-id)
        (testing "the remapping stays, without a creator"
          (is (= [nil]
                 (t2/select-fn-vec :creator_id :model/RemoteSyncTableRemapping :database_id db-id))))))))

(deftest ^:synchronized remapping-is-deleted-with-its-database-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Database {other-db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")
                                                               (remapping other-db-id "tasks" "feature_tasks")])
        (t2/delete! :model/Database :id other-db-id)
        (testing "only the remapping of the other Database stays"
          (is (= #{"feature_tickets"}
                 (t2/select-fn-set :to_table_name :model/RemoteSyncTableRemapping
                                   :database_id [:in [db-id other-db-id]]))))))))

(deftest ^:synchronized remapping-is-deleted-with-its-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (worktree.tu/with-worktree [other-worktree-id]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (mdb/with-worktree-scope worktree-id
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")]))
        (mdb/with-worktree-scope other-worktree-id
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "other_tickets")]))
        (t2/delete! :model/RemoteSyncWorktree :id worktree-id)
        (testing "only the remapping of the other worktree stays"
          (is (= #{"other_tickets"}
                 (mdb/with-all-worktrees-scope
                   (t2/select-fn-set :to_table_name :model/RemoteSyncTableRemapping :database_id db-id)))))))))

(defn- create-at-the-same-time!
  "Creates `rows-1` and `rows-2` in the worktree with `worktree-id` in two threads at the same time. Returns how many
  of the two calls gave each outcome: `:created`, or the message of the exception. After its first and after its
  second check of the stored remappings, each thread waits for the same check of the other thread, for at most half
  a second. So the checks that no lock puts in order run side by side, and a check under a lock that the other
  thread holds stops waiting."
  [worktree-id rows-1 rows-2]
  (let [check    (mt/original-fn #'table-remapping/check-table-remappings)
        barriers (vec (repeatedly 2 #(CyclicBarrier. 2)))
        checks   (atom {})
        create!  (fn [rows]
                   (future
                     (mdb/with-worktree-scope worktree-id
                       (try
                         (table-remapping/create-remote-sync-table-remappings! rows)
                         :created
                         (catch Exception e
                           (ex-message e))))))]
    (mt/with-dynamic-fn-redefs [table-remapping/check-table-remappings
                                (fn [rows]
                                  (try
                                    (check rows)
                                    (finally
                                      (let [thread (Thread/currentThread)
                                            n      (dec (get (swap! checks update thread (fnil inc 0)) thread))]
                                        (when-let [^CyclicBarrier barrier (get barriers n)]
                                          ;; throws when the other thread is late, or has stopped waiting
                                          (try
                                            (.await barrier 500 TimeUnit/MILLISECONDS)
                                            (catch Exception _)))))))]
      (frequencies (mapv deref [(create! rows-1) (create! rows-2)])))))

(deftest ^:synchronized creates-at-the-same-time-test
  (mt/initialize-if-needed! :db)
  (mt/with-additional-premium-features #{:remote-sync}
    ;; committed rows, since each of the two threads has a connection of its own
    (worktree.tu/with-committed-worktree [worktree-id]
      (let [db-id (t2/insert-returning-pk! :model/Database {:name (mt/random-name) :engine :h2 :details {}})]
        (try
          (testing "only one of two calls at the same time stores a remapping of a table"
            (doseq [[tables rows-1 rows-2]
                    [["the same original"
                      [(remapping db-id "tickets" "feature_tickets")]
                      [(remapping db-id "tickets" "other_tickets")]]
                     ["the same original without a schema, which no unique key backs"
                      [(assoc (remapping db-id "tasks" "feature_tasks") :from_schema nil)]
                      [(assoc (remapping db-id "tasks" "other_tasks") :from_schema nil)]]]]
              (testing tables
                (is (= {:created 1, "A table can't be in two remappings." 1}
                       (create-at-the-same-time! worktree-id rows-1 rows-2)))))
            (is (= 2 (mdb/with-worktree-scope worktree-id
                       (t2/count :model/RemoteSyncTableRemapping :database_id db-id)))))
          (finally
            (t2/delete! :model/Database :id db-id)))))))
