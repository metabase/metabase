(ns metabase-enterprise.workspaces.stored-row-writes-test
  "What a thread outside the scope of the copies does to the stored Table and Field rows of a table that has a linked
  copy: a write by a column other than the primary key, a locking read, and an update that reads a row in order to
  write it."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.app-db.core :as mdb]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copies-known]]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      ;; the default worktree follows remappings only in workspace mode
      (workspaces.tu/with-workspace-mode
        (thunk)))))

(def ^:private warehouse
  "A table `A` and a copy of it whose column `STORED_ROW_WRITES_V` has another type, and a table `B` with no copy. No
  other test has a column of that name, so a statement by that name meets only the rows of this warehouse."
  ["CREATE TABLE PUBLIC.A (ID INT PRIMARY KEY, STORED_ROW_WRITES_V INT)"
   "CREATE TABLE PUBLIC.B (ID INT PRIMARY KEY, W VARCHAR(10))"
   "CREATE SCHEMA WS"
   "CREATE TABLE WS.PUBLIC__A (ID INT PRIMARY KEY, STORED_ROW_WRITES_V VARCHAR(10))"])

(defn- raw
  "The value of `column`, by id, of the rows of `model` that match `conditions`, as stored, rows of copies included."
  [model column & conditions]
  (mdb/with-all-worktrees-scope
    (apply t2/select-fn->fn :id column (t2/table-name model) conditions)))

(defn- stored-pk
  "The id of the stored row of `model` that matches `conditions`."
  [model & conditions]
  (mdb/with-stored-rows-scope
    (apply t2/select-one-pk model conditions)))

(deftest writes-by-name-in-the-default-worktree-leave-the-rows-of-a-copy-test
  (testing "while a remapping is linked, a write in the default worktree by a column other than the primary key changes
            the stored row, and not the row of the copy, which has the names of its target"
    (copy.tu/do-with-copied-table!
     warehouse "A"
     (fn [database table-id]
       (let [copy-id    (copy.tu/copy-table-id database "A")
             field-id   (stored-pk :model/Field :table_id table-id :name "STORED_ROW_WRITES_V")
             copy-field (mdb/with-copy-rows-scope mdb/default-worktree-id
                          (t2/select-one-pk :model/Field :table_id copy-id :name "STORED_ROW_WRITES_V"))
             tables     (fn [column] (raw :model/Table column :id [:in [table-id copy-id]]))
             fields     (fn [column] (raw :model/Field column :id [:in [field-id copy-field]]))]
         (testing "premise: the default worktree has a linked copy, and each row of the copy has the names of its
                   target"
           (is (true? (mdb/worktree-copies?)))
           (is (= {table-id nil, copy-id mdb/default-worktree-id}
                  (raw :model/Table :remapping_worktree_id :db_id (:id database) :name "A")))
           (is (= {field-id nil, copy-field mdb/default-worktree-id}
                  (raw :model/Field :remapping_worktree_id :name "STORED_ROW_WRITES_V"))))
         (testing "control: an update of a Table by id"
           (is (= 1 (t2/update! :model/Table :id table-id {:caveats "by id"})))
           (is (= {table-id "by id", copy-id nil} (tables :caveats))))
         (testing "an update of a Table by Database and name"
           (is (= 1 (t2/update! :model/Table :db_id (:id database) :name "A" {:caveats "by name"})))
           (is (= {table-id "by name", copy-id nil} (tables :caveats))))
         (testing "an update of a Field by name"
           (is (= 1 (t2/update! :model/Field :name "STORED_ROW_WRITES_V" {:caveats "by name"})))
           (is (= {field-id "by name", copy-field nil} (fields :caveats))))
         (testing "a delete of a Field by name"
           (is (= 1 (t2/delete! :model/Field :name "STORED_ROW_WRITES_V")))
           (is (= [copy-field] (keys (fields :id)))))
         (testing "a delete of a Table by Database and name"
           (is (= 1 (t2/delete! :model/Table :db_id (:id database) :name "A")))
           (is (= [copy-id] (keys (tables :id))))))))))

(deftest locking-read-in-the-default-worktree-returns-the-row-test
  (testing "while a remapping is linked, a SELECT ... FOR UPDATE of a Table or a Field in the default worktree returns
            the row"
    (copy.tu/do-with-copied-table!
     warehouse "A"
     (fn [database table-id]
       (let [other-id (stored-pk :model/Table :db_id (:id database) :name "B")
             field-id (stored-pk :model/Field :table_id other-id :name "W")
             ;; in a transaction of its own, so that the outer one goes on after a statement that the app DB refuses
             locked   (fn [model id]
                        (t2/with-transaction [_conn]
                          (t2/select-one-fn :name model :id id {:for :update})))]
         (testing "control: with no copy"
           (with-copies-known false
             (is (= "B" (locked :model/Table other-id)))))
         (testing "premise: the default worktree has a linked copy"
           (is (true? (mdb/worktree-copies?))))
         (testing "a Table with no copy"
           (is (= "B" (locked :model/Table other-id))))
         (testing "a Table with a copy"
           (is (= "A" (locked :model/Table table-id))))
         (testing "a Field of a Table with no copy"
           (is (= "W" (locked :model/Field field-id)))))))))

(defn- do-with-copy-of-a-worktree!
  "Call `f` with the id of a worktree other than the default one, which has a synced and linked copy of `PUBLIC.A`, and
  the id of the stored Field `STORED_ROW_WRITES_V` of `PUBLIC.A`. The default worktree has no copy."
  [f]
  (copy.tu/do-with-warehouse!
   warehouse
   (fn [database]
     (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "copies"}]
       (sync/sync-database! (:id database))
       ;; as in `copy.tu/do-with-copied-table!`: drop the Table that this sync listed in the schema of the copies
       (t2/delete! :model/Table :db_id (:id database) :schema "WS")
       (mdb/with-worktree-scope worktree-id
         (copy.tu/remap! database "A")
         (copy.tu/sync-copy! database "A"))
       (f worktree-id (stored-pk :model/Field
                                 :table_id (stored-pk :model/Table :db_id (:id database) :name "A")
                                 :name "STORED_ROW_WRITES_V"))))))

(defn- stored-type
  "The `database_type` of the stored Field with `field-id`."
  [field-id]
  (mdb/with-stored-rows-scope
    (t2/select-one-fn :database_type :model/Field :id field-id)))

(deftest update-grouped-in-a-worktree-writes-the-value-that-its-copy-has-test
  (testing "in a worktree that follows a copy of its own, update-grouped! of a Field of the target changes the stored
            row, also when the new value is the one that the Field of the copy has"
    (do-with-copy-of-a-worktree!
     (fn [worktree-id field-id]
       (let [set-type! (fn [database-type]
                         (mdb/with-worktree-scope worktree-id
                           (mdb/update-grouped! :model/Field [{:id field-id :database_type database-type}])))]
         (testing "premise: the worktree reads the type of the copy, which the stored row does not have"
           (is (= "INTEGER" (stored-type field-id)))
           (is (= "CHARACTER VARYING"
                  (mdb/with-worktree-scope worktree-id
                    (t2/select-one-fn :database_type :model/Field :id field-id)))))
         (testing "control: a value that neither row has"
           (set-type! "NUMERIC")
           (is (= "NUMERIC" (stored-type field-id))))
         (testing "the value that the Field of the copy has"
           (set-type! "CHARACTER VARYING")
           (is (= "CHARACTER VARYING" (stored-type field-id)))))))))

(deftest update-batched-in-a-worktree-gives-its-hooks-the-row-that-it-writes-test
  (testing "in a worktree that follows a copy of its own, update-batched! of a Field of the target gives before-update
            and after-update the stored row, which is the row that it writes, and not the row of the copy"
    (do-with-copy-of-a-worktree!
     (fn [worktree-id field-id]
       (let [types-before (fn [thunk]
                            (let [seen (atom {})
                                  see! (fn [hook id->stored]
                                         (swap! seen assoc hook (update-vals id->stored :database_type)))]
                              (thunk #(mdb/update-batched! :model/Field [{:id field-id :database_type %}]
                                                           {:before-update (fn [_updates id->stored]
                                                                             (see! :before-update id->stored)
                                                                             nil)
                                                            :after-update  (fn [_updates id->stored _id->updated]
                                                                             (see! :after-update id->stored))}))
                              @seen))]
         (testing "control: inside with-stored-rows"
           (is (= {:before-update {field-id "INTEGER"}, :after-update {field-id "INTEGER"}}
                  (types-before (fn [update!]
                                  (mdb/with-worktree-scope worktree-id
                                    (mdb/with-stored-rows (update! "NUMERIC"))))))))
         (testing "premise: the update changed the stored row"
           (is (= "NUMERIC" (stored-type field-id))))
         (testing "in the worktree"
           (is (= {:before-update {field-id "NUMERIC"}, :after-update {field-id "NUMERIC"}}
                  (types-before (fn [update!]
                                  (mdb/with-worktree-scope worktree-id
                                    (update! "DECIMAL"))))))))))))
