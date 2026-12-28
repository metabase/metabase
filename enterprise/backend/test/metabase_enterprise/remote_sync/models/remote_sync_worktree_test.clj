(ns metabase-enterprise.remote-sync.models.remote-sync-worktree-test
  (:require
   [clojure.test :refer :all]
   [metabase-enterprise.remote-sync.db :as remote-sync.db]
   [metabase-enterprise.remote-sync.models.remote-sync-worktree :as remote-sync-worktree]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.events.core :as events]
   [metabase.events.test-util :as events.tu]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest create-remote-sync-worktree-publishes-event-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (let [published (atom [])]
      ;; `with-redefs`, since `publish-event!` is a multimethod
      (with-redefs [events/publish-event! (fn [topic event]
                                            (swap! published conj [topic event])
                                            event)]
        (let [{worktree-id :id} (remote-sync-worktree/create-remote-sync-worktree! {:branch "event-test-branch"})]
          (testing "creating a worktree publishes its creation"
            (is (= [[:event/remote-sync-worktree-create {:worktree-id worktree-id}]]
                   (filterv (comp #{:event/remote-sync-worktree-create} first) @published)))))))))

(deftest create-remote-sync-worktree-is-all-or-nothing-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (testing "a worktree whose built-in rows can't be created is not stored, so its branch can be tried again"
      (mt/with-dynamic-fn-redefs [remote-sync/ensure-built-ins! (fn [] (throw (ex-info "No built-in rows" {})))]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No built-in rows"
                              (remote-sync-worktree/create-remote-sync-worktree! {:branch "tasks"}))))
      (is (not (t2/exists? :model/RemoteSyncWorktree :branch "tasks")))
      (is (=? {:branch "tasks"} (remote-sync-worktree/create-remote-sync-worktree! {:branch "tasks"}))))))

(defn- worktree-with-remapping!
  "Inserts a worktree with one remapping for each pair of a Database id and a replacement name in
  `db-ids-and-replacement-names`; the replacement is the table `<name>` in the schema `mb__isolation`
  of that Database. Returns the id of the worktree."
  [& db-ids-and-replacement-names]
  (let [worktree-id (t2/insert-returning-pk! :model/RemoteSyncWorktree {:branch (mt/random-name)})]
    (mdb/with-worktree-scope worktree-id
      (t2/insert! :model/RemoteSyncTableRemapping
                  (for [[db-id replacement-name] (partition 2 db-ids-and-replacement-names)]
                    {:database_id     db-id
                     :from_schema     "public"
                     :from_table_name (mt/random-name)
                     :to_schema       "mb__isolation"
                     :to_table_name   replacement-name})))
    worktree-id))

(deftest delete-remote-sync-worktrees-drops-only-their-replacement-tables-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [deleted-id (worktree-with-remapping! db-id "feature_tickets")
            kept-id    (worktree-with-remapping! db-id "feature_tasks")
            dropped    (atom [])]
        ;; no warehouse here: the drop is replaced by one that records the remappings it gets
        (mt/with-dynamic-fn-redefs [remote-sync-worktree/delete-replacement-tables! (fn [remappings]
                                                                                      (swap! dropped into remappings)
                                                                                      nil)]
          (remote-sync-worktree/delete-remote-sync-worktrees! [deleted-id] {:delete-tables? true}))
        (testing "the replacement table of the deleted worktree is dropped, and that of the other worktree is not"
          (is (=? [{:database_id db-id :to_schema "mb__isolation" :to_table_name "feature_tickets"}]
                  @dropped)))
        (testing "the remapping of the deleted worktree is deleted"
          (is (= [] (remote-sync.db/table-remappings-of-worktrees [deleted-id]))))
        (testing "the other worktree keeps its remapping"
          (is (= ["feature_tasks"]
                 (map :to_table_name (remote-sync.db/table-remappings-of-worktrees [kept-id])))))))))

(deftest delete-remote-sync-worktrees-keeps-worktree-when-drop-fails-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [worktree-id (worktree-with-remapping! db-id "feature_tickets")]
        (mt/with-dynamic-fn-redefs [remote-sync-worktree/delete-replacement-tables!
                                    (fn [_remappings]
                                      (throw (ex-info "The table can't be dropped." {})))]
          (testing "the failure of the drop is thrown"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The table can't be dropped"
                                  (remote-sync-worktree/delete-remote-sync-worktrees!
                                   [worktree-id] {:delete-tables? true})))))
        (testing "the worktree and its remapping stay"
          (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
          (is (= ["feature_tickets"]
                 (map :to_table_name (remote-sync.db/table-remappings-of-worktrees [worktree-id])))))))))

(deftest delete-remote-sync-worktrees-can-be-retried-after-failed-drop-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (mt/with-temp [:model/Database {db-id :id}       {}
                   :model/Database {other-db-id :id} {}]
      (let [worktree-id (worktree-with-remapping! db-id "tasks" other-db-id "tickets" db-id "comments")
            delete!     (fn [undroppable]
                          (let [dropped (atom #{})]
                            ;; `with-redefs`, since `drop-transform-target!` is a multimethod
                            (with-redefs [driver/drop-transform-target!
                                          (fn [_driver database {:keys [schema], table-name :name}]
                                            (when (= undroppable table-name)
                                              (throw (ex-info "The table can't be dropped." {})))
                                            (swap! dropped conj [(:id database) schema table-name]))]
                              (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id] {:delete-tables? true}))
                            @dropped))]
        (testing "the failure of one of several drops is thrown, and keeps the worktree and every remapping"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"The table can't be dropped"
                                (delete! "tickets")))
          (is (t2/exists? :model/RemoteSyncWorktree :id worktree-id))
          (is (= #{"tasks" "tickets" "comments"}
                 (into #{} (map :to_table_name) (remote-sync.db/table-remappings-of-worktrees [worktree-id])))))
        (testing "the next call drops each table in its own Database, and deletes the worktree"
          (is (= #{[db-id "mb__isolation" "tasks"]
                   [other-db-id "mb__isolation" "tickets"]
                   [db-id "mb__isolation" "comments"]}
                 (delete! nil)))
          (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id))))))))

(deftest delete-replacement-tables-refuses-other-schemas-test
  (testing "a table outside the schemas for replacement tables is refused before any table is dropped"
    (mt/with-model-cleanup [:model/RemoteSyncWorktree]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [worktree-id (worktree-with-remapping! db-id "tasks" db-id "tickets")
              remappings  (-> (vec (remote-sync.db/table-remappings-of-worktrees [worktree-id]))
                              (assoc-in [1 :to_schema] "public"))
              dropped     (atom [])]
          ;; `with-redefs`, since `drop-transform-target!` is a multimethod
          (with-redefs [driver/drop-transform-target! (fn [_driver _database target] (swap! dropped conj target))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"A table in the schema public is not a replacement table"
                                  (remote-sync-worktree/delete-replacement-tables! remappings))))
          (is (= [] @dropped)))))))

(deftest delete-replacement-tables-statement-count-test
  (testing "several remappings take as many statements as one, not counting the driver's drop"
    (mt/with-model-cleanup [:model/RemoteSyncWorktree]
      (mt/with-temp [:model/Database {db-id :id}       {}
                     :model/Database {other-db-id :id} {}]
        (let [worktree-id (worktree-with-remapping! db-id "tasks" other-db-id "tickets" db-id "comments")
              remappings  (vec (remote-sync.db/table-remappings-of-worktrees [worktree-id]))
              counted     (fn [remappings]
                            (events.tu/statement-count! #(remote-sync-worktree/delete-replacement-tables! remappings)))]
          ;; `with-redefs`, since `drop-transform-target!` is a multimethod
          (with-redefs [driver/drop-transform-target! (constantly nil)]
            (counted remappings)
            (is (= (counted (subvec remappings 0 1)) (counted remappings)))))))))

(deftest delete-remote-sync-worktrees-statement-count-does-not-grow-with-worktrees-test
  (mt/with-model-cleanup [:model/RemoteSyncWorktree]
    (mt/with-temp [:model/Database {db-id :id} {}]
      (let [counted (fn [n]
                      (let [worktree-ids (vec (repeatedly n #(worktree-with-remapping! db-id (mt/random-name))))]
                        (events.tu/statement-count!
                         #(remote-sync-worktree/delete-remote-sync-worktrees! worktree-ids {:delete-tables? true}))))]
        ;; the count is of the app database statements of the delete itself: the drop, which runs in the warehouse,
        ;; is replaced
        (mt/with-dynamic-fn-redefs [remote-sync-worktree/delete-replacement-tables! (constantly nil)]
          (counted 1)
          (is (= (counted 2) (counted 6))))))))

(deftest delete-remote-sync-worktrees-without-their-tables-test
  (testing "without `:delete-tables?`, the worktree and its remappings are deleted and no replacement table is dropped"
    (mt/with-model-cleanup [:model/RemoteSyncWorktree]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [worktree-id (worktree-with-remapping! db-id "feature_tickets")
              dropped     (atom [])]
          (mt/with-dynamic-fn-redefs [remote-sync-worktree/delete-replacement-tables!
                                      (fn [remappings] (swap! dropped into remappings) nil)]
            (remote-sync-worktree/delete-remote-sync-worktrees! [worktree-id]))
          (is (= [] @dropped))
          (is (not (t2/exists? :model/RemoteSyncWorktree :id worktree-id)))
          (is (= [] (remote-sync.db/table-remappings-of-worktrees [worktree-id]))))))))

(deftest delete-remote-sync-worktrees-event-test
  (testing "a delete publishes one event with every worktree, and the delete event of their remappings before it"
    (mt/with-model-cleanup [:model/RemoteSyncWorktree]
      (mt/with-temp [:model/Database {db-id :id} {}]
        (let [worktree-ids [(worktree-with-remapping! db-id "feature_tickets")
                            (worktree-with-remapping! db-id "feature_tasks")]]
          (is (=? [[:event/remote-sync-table-remapping-delete
                    {:changes [{:previous-object {:to_table_name "feature_tickets"}}
                               {:previous-object {:to_table_name "feature_tasks"}}]}]
                   [:event/remote-sync-worktree-delete
                    {:changes (mapv (fn [id] {:previous-object {:id id}}) worktree-ids)}]]
                  (events.tu/published-events!
                   #(remote-sync-worktree/delete-remote-sync-worktrees! worktree-ids)))))))))
