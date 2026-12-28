(ns metabase-enterprise.remote-sync.models.remote-sync-table-remapping-test
  (:require
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.remote-sync.models.remote-sync-table-remapping :as table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.models.interface :as mi]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(defn- remapping
  "A row that replaces the table `public`.`from-name` of the Database with `db-id` with the table
  `mb__isolation`.`<to-name>`."
  [db-id from-name to-name]
  {:database_id     db-id
   :from_schema     "public"
   :from_table_name from-name
   :to_schema       "mb__isolation"
   :to_table_name   to-name})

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

(deftest ^:synchronized events-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [rows    [(remapping db-id "tickets" "feature_tickets") (remapping db-id "tasks" "feature_tasks")]
              created (atom nil)]
          (testing "a create publishes one event with every row"
            (is (=? [[:event/remote-sync-table-remapping-create
                      {:changes [{:object {:to_table_name "feature_tickets"}}
                                 {:object {:to_table_name "feature_tasks"}}]}]]
                    (events.tu/published-events!
                     #(reset! created (table-remapping/create-remote-sync-table-remappings! rows))))))
          (testing "a delete publishes one event with every row"
            (is (=? [[:event/remote-sync-table-remapping-delete
                      {:changes [{:previous-object {:to_table_name "feature_tickets"}}
                                 {:previous-object {:to_table_name "feature_tasks"}}]}]]
                    (events.tu/published-events!
                     #(table-remapping/delete-remote-sync-table-remappings! (mapv :id @created)))))))))))

(deftest ^:synchronized events-follow-a-create-and-precede-a-delete-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [published (atom [])]
          ;; `with-redefs`, since `publish-event!` is a multimethod
          (with-redefs [events/publish-event! (fn [topic event]
                                                (swap! published conj
                                                       [topic (t2/count :model/RemoteSyncTableRemapping
                                                                        :database_id db-id)])
                                                event)]
            (let [[{remapping-id :id}] (table-remapping/create-remote-sync-table-remappings!
                                        [(remapping db-id "tickets" "feature_tickets")])]
              (table-remapping/delete-remote-sync-table-remappings! [remapping-id])))
          (testing "the remapping is stored when each event is published"
            (is (= [[:event/remote-sync-table-remapping-create 1]
                    [:event/remote-sync-table-remapping-delete 1]]
                   @published))))))))

(deftest ^:synchronized tables-of-other-schemas-and-databases-test
  (testing "a table with another schema, or of another Database, is another table"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id}       {}
                     :model/Database {other-db-id :id} {}]
        (mdb/with-worktree-scope worktree-id
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")])
          (is (=? [{:id pos-int?} {:id pos-int?} {:id pos-int?}]
                  (table-remapping/create-remote-sync-table-remappings!
                   [(assoc (remapping db-id "tickets" "main_tickets") :from_schema "main")
                    (assoc (remapping db-id "tasks" "feature_tickets") :to_schema "mb__isolation_other")
                    (remapping other-db-id "tickets" "feature_tickets")]))))))))

(deftest ^:synchronized no-remappings-test
  (is (= [] (table-remapping/create-remote-sync-table-remappings! []))))

(deftest ^:synchronized refused-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (testing "in the main app"
        (is (=? {:status-code 400}
                (ex-data (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be remapped in the main app"
                                               (table-remapping/create-remote-sync-table-remappings!
                                                [(remapping db-id "tickets" "feature_tickets")])))))))
      (testing "in the scope of all worktrees"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be remapped in the main app"
                              (mdb/with-all-worktrees-scope
                                (table-remapping/create-remote-sync-table-remappings!
                                 [(remapping db-id "tickets" "feature_tickets")])))))
      (mdb/with-worktree-scope worktree-id
        (testing "a replacement whose schema does not start with the isolation prefix"
          (is (=? {:status-code 400}
                  (ex-data (is (thrown-with-msg? clojure.lang.ExceptionInfo #"schema of a replacement table must start"
                                                 (table-remapping/create-remote-sync-table-remappings!
                                                  [(assoc (remapping db-id "tickets" "feature_tickets")
                                                          :to_schema "public")])))))))
        (testing "an original whose schema starts with the isolation prefix, as a replacement of another worktree does"
          (is (=? {:status-code 400}
                  (ex-data (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                                 #"schema of an original table can't start with"
                                                 (table-remapping/create-remote-sync-table-remappings!
                                                  [(assoc (remapping db-id "tickets" "feature_tickets")
                                                          :from_schema "mb__isolation_other")])))))))))))

(deftest ^:synchronized refused-batch-stores-no-remapping-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")])
        ;; the two rows of each batch have different columns, so each row has an INSERT statement of its own
        (testing "the model refuses a row of the second statement"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"schema of a replacement table must start"
                                (table-remapping/create-remote-sync-table-remappings!
                                 [(remapping db-id "tasks" "feature_tasks")
                                  (assoc (remapping db-id "labels" "feature_labels")
                                         :to_schema "public" :creator_id nil)])))
          (is (not (t2/exists? :model/RemoteSyncTableRemapping :from_table_name "tasks"))))
        (testing "a unique key refuses a row of the second statement"
          (is (thrown? Exception
                       (table-remapping/create-remote-sync-table-remappings!
                        [(remapping db-id "notes" "feature_notes")
                         (assoc (remapping db-id "labels" "feature_tickets") :creator_id nil)])))
          (is (not (t2/exists? :model/RemoteSyncTableRemapping :from_table_name "notes"))))))))

(deftest ^:synchronized refused-update-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id}       {}
                   :model/Database {other-db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [row                  (remapping db-id "tickets" "feature_tickets")
              [{remapping-id :id}] (table-remapping/create-remote-sync-table-remappings! [row])]
          (doseq [[column value] {:database_id     other-db-id
                                  :from_schema     "main"
                                  :from_table_name "tasks"
                                  :to_schema       "mb__isolation_other"
                                  :to_table_name   "feature_tasks"}]
            (testing column
              (is (=? {:status-code 400}
                      (ex-data (is (thrown-with-msg? clojure.lang.ExceptionInfo #"can't be changed"
                                                     (t2/update! :model/RemoteSyncTableRemapping :id remapping-id
                                                                 {column value}))))))
              (is (=? row (t2/select-one :model/RemoteSyncTableRemapping :id remapping-id)))))
          (testing "another column can change"
            (is (= 1 (t2/update! :model/RemoteSyncTableRemapping :id remapping-id
                                 {:creator_id (mt/user->id :rasta)})))))))))

(deftest ^:synchronized refused-move-to-another-worktree-test
  (worktree.tu/with-worktree [worktree-id]
    (worktree.tu/with-worktree [other-worktree-id]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [[{remapping-id :id}] (mdb/with-worktree-scope worktree-id
                                     (table-remapping/create-remote-sync-table-remappings!
                                      [(remapping db-id "tickets" "feature_tickets")]))]
          (doseq [[scope-name scope] {"its worktree"  (assoc mdb/default-worktree-scope :worktree-id worktree-id)
                                      "all worktrees" mdb/all-worktrees-scope}
                  target             [mdb/default-worktree-id other-worktree-id]]
            (testing (format "in the scope of %s, a remapping can't be moved to worktree %d" scope-name target)
              (is (thrown? clojure.lang.ExceptionInfo
                           (mdb/do-with-worktree-scope
                            scope
                            #(t2/update! :model/RemoteSyncTableRemapping :id remapping-id {:worktree_id target}))))
              (is (mdb/with-worktree-scope worktree-id
                    (t2/exists? :model/RemoteSyncTableRemapping :id remapping-id))))))))))

(deftest ^:synchronized only-admins-read-and-write-remappings-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [[row] (table-remapping/create-remote-sync-table-remappings!
                     [(remapping db-id "tickets" "feature_tickets")])]
          (doseq [[user allowed?] {:crowberto true, :rasta false}]
            (mt/with-test-user user
              (is (= allowed? (mi/can-read? (t2/hydrate row :can_read))))
              (is (= allowed? (mi/can-write? (t2/hydrate row :can_write)))))))))))

(deftest ^:synchronized unique-keys-test
  (testing "the database refuses a second remapping of a worktree with the same original, and a second remapping of any
            worktree with the same replacement"
    (worktree.tu/with-worktree [worktree-id]
      (worktree.tu/with-worktree [other-worktree-id]
        (mt/with-temp [:model/Database {db-id :id} {}]
          ;; in a transaction of its own, since a refused statement ends a PostgreSQL transaction
          (let [refused?! (fn [rows]
                            (try
                              (t2/with-transaction [_conn]
                                (table-remapping/create-remote-sync-table-remappings! rows))
                              false
                              (catch Exception _
                                true)))]
            (mdb/with-worktree-scope worktree-id
              (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")])
              (is (refused?! [(remapping db-id "tickets" "feature_tasks")]))
              (is (refused?! [(remapping db-id "tasks" "feature_tickets")]))
              (is (refused?! [(remapping db-id "tasks" "feature_tasks") (remapping db-id "labels" "feature_tasks")]))
              (is (= 1 (t2/count :model/RemoteSyncTableRemapping))))
            (mdb/with-worktree-scope other-worktree-id
              (testing "another worktree can't use the same replacement"
                (is (refused?! [(remapping db-id "tasks" "feature_tickets")])))
              (testing "another worktree can replace the same original"
                (is (=? [{:id pos-int?}]
                        (table-remapping/create-remote-sync-table-remappings!
                         [(remapping db-id "tickets" "other_tickets")])))))))))))

(deftest ^:synchronized names-that-differ-in-letter-case-test
  (testing "tables whose names differ only in letter case are different tables, on every application database"
    (worktree.tu/with-worktree [worktree-id]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (mdb/with-worktree-scope worktree-id
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "tickets" "feature_tickets")])
          (table-remapping/create-remote-sync-table-remappings! [(remapping db-id "Tickets" "feature_Tickets")
                                                                 (remapping db-id "TICKETS" "feature_TICKETS")])
          (is (= #{"tickets" "Tickets" "TICKETS"}
                 (t2/select-fn-set :from_table_name :model/RemoteSyncTableRemapping :database_id db-id)))
          (testing "and so are tables whose schemas differ only in letter case"
            (is (=? [{:from_schema "PUBLIC"} {:to_schema "mb__isolation_DEV"}]
                    (table-remapping/create-remote-sync-table-remappings!
                     [(assoc (remapping db-id "tickets" "public_tickets") :from_schema "PUBLIC")
                      (assoc (remapping db-id "tasks" "feature_tickets") :to_schema "mb__isolation_DEV")])))))))))

(deftest ^:synchronized write-function-statement-counts-do-not-grow-with-rows-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [creator (fn [n]
                        #(table-remapping/create-remote-sync-table-remappings!
                          (for [_ (range n)]
                            (remapping db-id (mt/random-name) (mt/random-name)))))
              delete! (fn [n]
                        (let [ids (mapv :id ((creator n)))]
                          #(table-remapping/delete-remote-sync-table-remappings! ids)))
              counted! (fn [write! n] (events.tu/statement-count! (write! n)))]
          (testing "create"
            (counted! creator 1)
            (is (= (counted! creator 2) (counted! creator 6))))
          (testing "delete"
            (counted! delete! 1)
            (is (= (counted! delete! 2) (counted! delete! 6)))))))))

(deftest ^:synchronized missing-schema-or-name-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (doseq [column [:from_schema :from_table_name]]
          (testing (format "the database refuses a remapping without %s" (name column))
            ;; in a transaction of its own, since a refused statement ends a PostgreSQL transaction
            (is (thrown-with-msg? Exception (re-pattern (str "(?i)" (name column)))
                                  (t2/with-transaction [_conn]
                                    (t2/insert! :model/RemoteSyncTableRemapping
                                                (assoc (remapping db-id "tickets" "feature_tickets")
                                                       column nil)))))))))))

(deftest ^:synchronized update-changes-updated-at-test
  (worktree.tu/with-worktree [worktree-id]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (mdb/with-worktree-scope worktree-id
        (let [old-time             (t/offset-date-time 2020 1 1)
              [{remapping-id :id}] (t2/insert-returning-instances! :model/RemoteSyncTableRemapping
                                                                   (assoc (remapping db-id "tickets" "feature_tickets")
                                                                          :created_at old-time
                                                                          :updated_at old-time))
              updated-at           #(t2/select-one-fn :updated_at :model/RemoteSyncTableRemapping :id remapping-id)]
          (is (t/before? (updated-at) (t/offset-date-time 2020 1 3)))
          (t2/update! :model/RemoteSyncTableRemapping :id remapping-id {:creator_id (mt/user->id :rasta)})
          (is (t/after? (updated-at) (t/offset-date-time 2020 1 3))))))))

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
