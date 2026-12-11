(ns metabase-enterprise.workspaces.worktree-copy-test
  "The metadata of the tables that a transform run in a remote sync worktree writes into the worktree's own workspace:
  the worktree sees its copy's tables and columns, and no other worktree does."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.dependencies.test-util :as deps.test]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.sync.core :as sync]
   [metabase.sync.sync :as sync.sync]
   [metabase.sync.updates :as sync.updates]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces :transforms-basic}
      (thunk))))

(defn- do-with-warehouse!
  "[[ws.worktree.tu/do-with-warehouse!]] with transforms turned on."
  [statements f]
  (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
    (ws.worktree.tu/do-with-warehouse! statements f)))

(defn- complete-run!
  "Finish a run, in the worktree with `worktree-id`, of a transform of `database` whose target is `PUBLIC.<table-name>`,
  and return the transform as it is then. The run publishes its event only with `:publish-events?` true."
  [worktree-id database table-name & {:keys [publish-events?] :or {publish-events? false}}]
  (mdb/with-worktree-scope worktree-id
    (let [transform (t2/insert-returning-instance!
                     :model/Transform
                     {:name   (str "copy-" table-name "-" (u/generate-nano-id))
                      :source {:type  :query
                               :query (lib/native-query (lib-be/application-database-metadata-provider (:id database))
                                                        "SELECT 1 AS ID")}
                      :target {:type :table :schema "PUBLIC" :name table-name}})]
      (transforms-base.u/complete-execution! transform {:publish-events? publish-events?})
      (t2/select-one :model/Transform :id (:id transform)))))

(defn- table-id
  "The id of the Table `PUBLIC.<table-name>` of `database`, as the worktree this thread works in names it."
  [database table-name]
  (t2/select-one-pk :model/Table :db_id (:id database) :schema "PUBLIC" :name table-name))

(defn- listed?
  "Whether the worktree with `worktree-id` lists the table `PUBLIC.<table-name>` of `database`."
  [worktree-id database table-name]
  (mdb/with-worktree-scope worktree-id
    (t2/exists? :model/Table :db_id (:id database) :schema "PUBLIC" :name table-name :active true)))

(defn- columns
  "The active columns of the table `PUBLIC.<table-name>` of `database` in the worktree with `worktree-id`, as
  `{name base-type}`."
  [worktree-id database table-name]
  (mdb/with-worktree-scope worktree-id
    (into {} (map (juxt :name :base_type))
          (t2/select :model/Field :table_id (table-id database table-name) :active true))))

(defn- copy-record-counts [worktree-id]
  (mdb/with-all-worktrees-scope
    {:tables (t2/count :model/TableWorkspaceCopy :worktree_id worktree-id)
     :fields (t2/count :model/FieldWorkspaceCopy :worktree_id worktree-id)}))

(deftest copy-metadata-follows-the-worktree-test
  (do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
    "CREATE SCHEMA WS_A"
    "CREATE SCHEMA WS_B"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"
    "CREATE TABLE WS_A.PUBLIC__NEW_ONE (ID INT)"
    "CREATE TABLE WS_B.PUBLIC__NEW_ONE (ID INT, LABEL VARCHAR(10))"]
   (fn [database]
     (let [b-id (atom nil)]
       (worktree.tu/with-worktree [a-id]
         (worktree.tu/with-worktree [b]
           (reset! b-id b)
           (ws.worktree.tu/own-workspace! a-id database "WS_A")
           (ws.worktree.tu/own-workspace! b database "WS_B")
           (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
           (ws.worktree.tu/remap! a-id database "WS_A" "NEW_ONE")
           (ws.worktree.tu/remap! b database "WS_B" "NEW_ONE")
           (sync/sync-database! (:id database))
           (is (= {"ID" :type/Integer "TOTAL" :type/Integer}
                  (columns mdb/default-worktree-id database "ORDERS")))
           (testing "after a run in a worktree"
             (complete-run! a-id database "ORDERS")
             (testing "a column that only the copy has is active in that worktree, and one that only production has is not"
               (is (= {"ID" :type/Integer "EXTRA" :type/Text}
                      (columns a-id database "ORDERS"))))
             (testing "the default worktree and another worktree see the production columns"
               (is (= {"ID" :type/Integer "TOTAL" :type/Integer}
                      (columns mdb/default-worktree-id database "ORDERS")))
               (is (= {"ID" :type/Integer "TOTAL" :type/Integer}
                      (columns b database "ORDERS")))))
           (testing "a table that only the worktree has"
             (let [transform (complete-run! a-id database "NEW_ONE")]
               (testing "is listed in that worktree only"
                 (is (listed? a-id database "NEW_ONE"))
                 (is (not (listed? mdb/default-worktree-id database "NEW_ONE")))
                 (is (not (listed? b database "NEW_ONE"))))
               (testing "is the target table of its transform"
                 (is (= (table-id database "NEW_ONE") (:target_table_id transform))))))
           (testing "two worktrees whose copies have the same new table share one Table row"
             (complete-run! b database "NEW_ONE")
             (is (= 1 (t2/count :model/Table :db_id (:id database) :name "NEW_ONE")))
             (is (= {"ID" :type/Integer} (columns a-id database "NEW_ONE")))
             (is (= {"ID" :type/Integer "LABEL" :type/Text} (columns b database "NEW_ONE")))
             (is (= {:tables 2 :fields 3} (copy-record-counts a-id)))
             (is (= {:tables 1 :fields 2} (copy-record-counts b))))
           (testing "when production gets the table, a sync in the default worktree keeps the ids of its rows"
             (let [table-id-before (table-id database "NEW_ONE")
                   field-ids-before (mdb/with-default-worktree-scope
                                      (t2/select-fn-set :id :model/Field :table_id table-id-before))]
               (ws.worktree.tu/exec! (:details database) "CREATE TABLE PUBLIC.NEW_ONE (ID INT, LABEL VARCHAR(10))")
               (sync/sync-database! (:id database))
               (is (= table-id-before (table-id database "NEW_ONE")))
               (is (listed? mdb/default-worktree-id database "NEW_ONE"))
               (is (= field-ids-before (mdb/with-default-worktree-scope
                                         (t2/select-fn-set :id :model/Field :table_id table-id-before))))
               (is (= {"ID" :type/Integer "LABEL" :type/Text}
                      (columns mdb/default-worktree-id database "NEW_ONE")))))
           (testing "a full sync of the database does not change what a worktree sees"
             (is (= {"ID" :type/Integer "EXTRA" :type/Text} (columns a-id database "ORDERS")))
             (is (= {"ID" :type/Integer} (columns a-id database "NEW_ONE")))))
         (testing "deleting a worktree deletes its copy records"
           (is (= {:tables 0 :fields 0} (copy-record-counts @b-id)))
           (is (= {:tables 2 :fields 3} (copy-record-counts a-id)))))))))

(deftest a-changed-workspace-deletes-the-worktrees-copy-records-test
  (do-with-warehouse!
   ["CREATE SCHEMA WS_A"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"]
   (fn [database]
     (worktree.tu/with-worktree [a-id]
       (let [record! (fn []
                       (ws.worktree.tu/own-workspace! a-id database "WS_A")
                       (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
                       (complete-run! a-id database "ORDERS")
                       (is (= {:tables 1 :fields 2} (copy-record-counts a-id))))]
         (testing "a new output schema deletes the copy records of the database"
           (record!)
           (ws.worktree.tu/own-workspace! a-id database "WS_OTHER")
           (is (= {:tables 0 :fields 0} (copy-record-counts a-id))))
         (testing "the same output schema keeps them"
           (record!)
           (ws.worktree.tu/own-workspace! a-id database "WS_A")
           (is (= {:tables 1 :fields 2} (copy-record-counts a-id))))
         (testing "a cleared workspace deletes them"
           (mdb/with-worktree-scope a-id
             (ws/clear-current-workspace!))
           (is (= {:tables 0 :fields 0} (copy-record-counts a-id)))))))))

(deftest a-production-coercion-stays-whole-in-the-worktree-test
  (do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, CREATED VARCHAR(30))"
    "CREATE SCHEMA WS_A"
    "CREATE SCHEMA WS_B"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, CREATED VARCHAR(30))"
    "CREATE TABLE WS_B.PUBLIC__ORDERS (ID INT, CREATED TIMESTAMP)"]
   (fn [database]
     (worktree.tu/with-worktree [a-id]
       (worktree.tu/with-worktree [b-id]
         (ws.worktree.tu/own-workspace! a-id database "WS_A")
         (ws.worktree.tu/own-workspace! b-id database "WS_B")
         (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
         (ws.worktree.tu/remap! b-id database "WS_B" "ORDERS")
         (sync/sync-database! (:id database))
         (let [field-id (t2/select-one-pk :model/Field :table_id (table-id database "ORDERS") :name "CREATED")
               types    (fn [worktree-id]
                          (mdb/with-worktree-scope worktree-id
                            (into {} (t2/select-one [:model/Field :base_type :effective_type :coercion_strategy]
                                                    :id field-id))))
               coerced  {:base_type         :type/Text
                         :effective_type    :type/DateTime
                         :coercion_strategy :Coercion/ISO8601->DateTime}]
           (t2/update! :model/Field :id field-id (dissoc coerced :base_type))
           (complete-run! a-id database "ORDERS")
           (complete-run! b-id database "ORDERS")
           (testing "a copy whose column has the production type keeps the production coercion"
             (is (= coerced (types a-id))))
           (testing "a copy whose column has another type has that type and no coercion"
             (is (= {:base_type :type/DateTime :effective_type :type/DateTime :coercion_strategy nil}
                    (types b-id))))
           (testing "the default worktree keeps the coercion"
             (is (= coerced (types mdb/default-worktree-id))))))))))

(deftest copy-columns-match-fields-as-sync-does-test
  (do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, \"Total\" INT)"
    "CREATE TABLE PUBLIC.TWINS (ID INT, \"id\" INT)"
    "CREATE SCHEMA WS_A"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, \"total\" INT)"
    "CREATE TABLE WS_A.PUBLIC__TWINS (ID INT, \"id\" INT)"]
   (fn [database]
     (worktree.tu/with-worktree [a-id]
       (ws.worktree.tu/own-workspace! a-id database "WS_A")
       (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
       (ws.worktree.tu/remap! a-id database "WS_A" "TWINS")
       (sync/sync-database! (:id database))
       (let [total-id (t2/select-one-pk :model/Field :table_id (table-id database "ORDERS") :name "Total")]
         (complete-run! a-id database "ORDERS")
         (testing "a column whose name differs from the Field's only in case is that Field, with the copy's name"
           (is (= {"ID" :type/Integer "total" :type/Integer} (columns a-id database "ORDERS")))
           (is (= "total" (mdb/with-worktree-scope a-id (t2/select-one-fn :name :model/Field :id total-id))))
           (is (= {"ID" :type/Integer "Total" :type/Integer} (columns mdb/default-worktree-id database "ORDERS")))))
       (testing "two columns that differ only in case are two Fields, as sync makes them"
         (complete-run! a-id database "TWINS")
         (is (= {"ID" :type/Integer "id" :type/Integer} (columns a-id database "TWINS")))
         (is (= 2 (t2/count :model/Field :table_id (table-id database "TWINS")))))))))

(deftest a-run-with-no-remapping-records-no-copy-test
  (do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
    "CREATE SCHEMA WS_A"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"
    "CREATE TABLE WS_A.PUBLIC__NEW_ONE (ID INT)"]
   (fn [database]
     (worktree.tu/with-worktree [a-id]
       (ws.worktree.tu/own-workspace! a-id database "WS_A")
       (sync/sync-database! (:id database))
       ;; no remapping, as when a schema change deleted it during the run: the worktree reads production
       (complete-run! a-id database "ORDERS")
       (complete-run! a-id database "NEW_ONE")
       (testing "the run records no copy and makes no Table"
         (is (= {:tables 0 :fields 0} (copy-record-counts a-id)))
         (is (nil? (table-id database "NEW_ONE"))))
       (ws.worktree.tu/exec! (:details database) "ALTER TABLE PUBLIC.ORDERS ADD COLUMN LATER INT")
       (sync/sync-database! (:id database))
       (testing "and the worktree sees a column that production gains"
         (is (= {"ID" :type/Integer "TOTAL" :type/Integer "LATER" :type/Integer}
                (columns a-id database "ORDERS"))))))))

(deftest sync-does-not-archive-a-table-a-worktree-copy-keeps-active-test
  (do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
    "CREATE SCHEMA WS_A"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"]
   (fn [database]
     (worktree.tu/with-worktree [a-id]
       (ws.worktree.tu/own-workspace! a-id database "WS_A")
       (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
       (sync/sync-database! (:id database))
       (let [id   (:target_table_id (complete-run! a-id database "ORDERS"))
             seen #(mdb/with-worktree-scope a-id
                     (into {} (t2/select-one [:model/Table :name :active :archived_at] :id id)))]
         (ws.worktree.tu/exec! (:details database) "DROP TABLE PUBLIC.ORDERS")
         (sync/sync-database! (:id database))
         (is (false? (t2/select-one-fn :active :model/Table :id id)))
         (is (= {:name "ORDERS" :active true :archived_at nil} (seen)))
         (testing "after the archive threshold, a sync does not archive a Table that a worktree's copy keeps active"
           (t2/update! :model/Table :id id {:deactivated_at (.minusDays (java.time.OffsetDateTime/now) 15)})
           (sync/sync-database! (:id database))
           (is (= {:name "ORDERS" :active true :archived_at nil} (seen)))
           (is (= id (:target_table_id (complete-run! a-id database "ORDERS")))))
         (testing "once no worktree has a copy of it, the Table is archived"
           (mdb/with-worktree-scope a-id
             (ws/clear-current-workspace!))
           (sync/sync-database! (:id database))
           (is (some? (t2/select-one-fn :archived_at :model/Table :id id)))))))))

(deftest a-partly-concurrent-insert-of-shared-fields-test
  (do-with-warehouse!
   ["CREATE SCHEMA WS_A"
    "CREATE TABLE WS_A.PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10), MORE INT)"]
   (fn [database]
     (worktree.tu/with-worktree [a-id]
       (ws.worktree.tu/own-workspace! a-id database "WS_A")
       (ws.worktree.tu/remap! a-id database "WS_A" "NEW_ONE")
       (let [raced?         (atom false)
             create-fields! (mt/original-fn #'sync.updates/create-fields!)]
         ;; once, between this run's read and its insert, another worktree's run inserts the row of EXTRA only
         (mt/with-dynamic-fn-redefs [sync.updates/create-fields!
                                     (fn [rows]
                                       (when (compare-and-set! raced? false true)
                                         (create-fields! (filter #(= "EXTRA" (:name %)) rows)))
                                       (create-fields! rows))]
           (is (some? (:target_table_id (complete-run! a-id database "NEW_ONE")))))
         (is @raced?)
         (is (= {"ID" :type/Integer "EXTRA" :type/Text "MORE" :type/Integer}
                (columns a-id database "NEW_ONE"))))))))

(deftest copy-record-writes-test
  (do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
    "CREATE TABLE PUBLIC.PEOPLE (ID INT)"
    "CREATE SCHEMA WS_A"
    "CREATE SCHEMA WS_B"
    "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT)"
    "CREATE TABLE WS_B.PUBLIC__ORDERS (ID INT)"]
   (fn [database]
     (do-with-warehouse!
      ["CREATE TABLE PUBLIC.OTHER (ID INT)"
       "CREATE SCHEMA WS_A"
       "CREATE TABLE WS_A.PUBLIC__OTHER (ID INT)"]
      (fn [other-database]
        (worktree.tu/with-worktree [a-id]
          (worktree.tu/with-worktree [b-id]
            (mdb/with-worktree-scope a-id
              (ws/set-worktree-workspace! [{:database_id (:id database) :schema "WS_A" :details (:details database)}
                                           {:database_id (:id other-database) :schema "WS_A"
                                            :details (:details other-database)}]))
            (ws.worktree.tu/own-workspace! b-id database "WS_B")
            (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
            (ws.worktree.tu/remap! b-id database "WS_B" "ORDERS")
            (mdb/with-worktree-scope a-id
              (ws.table-remapping/add-mapping! (:id other-database)
                                               {:db "" :schema "PUBLIC" :table "OTHER"}
                                               {:db "" :schema "WS_A" :table "PUBLIC__OTHER"}))
            (sync/sync-database! (:id database))
            (sync/sync-database! (:id other-database))
            (let [orders-id (table-id database "ORDERS")
                  people-id (table-id database "PEOPLE")
                  total-id  (t2/select-one-pk :model/Field :table_id orders-id :name "TOTAL")
                  person-id (t2/select-one-pk :model/Field :table_id people-id :name "ID")
                  field     {:field_id total-id :name "TOTAL" :base_type :type/Integer
                             :database_type "INTEGER" :database_position 0}]
              (testing "the default worktree and every worktree at once have no copy records to write"
                (is (thrown-with-msg? ExceptionInfo #"other than the default one"
                                      (table-workspace-copy/replace-table-copy! orders-id [field])))
                (is (thrown-with-msg? ExceptionInfo #"other than the default one"
                                      (mdb/with-all-worktrees-scope
                                        (table-workspace-copy/delete-copies-of-databases! [(:id database)]))))
                (is (thrown-with-msg? ExceptionInfo #"other than the default one"
                                      (table-workspace-copy/delete-all-copies!))))
              (testing "a copy of a Table has only Fields of that Table"
                (is (thrown-with-msg? ExceptionInfo #"only have Fields of that Table"
                                      (mdb/with-worktree-scope a-id
                                        (table-workspace-copy/replace-table-copy!
                                         orders-id [(assoc field :field_id person-id)])))))
              (complete-run! a-id database "ORDERS")
              (complete-run! b-id database "ORDERS")
              (complete-run! a-id other-database "OTHER")
              (testing "a second run runs as many statements for a copy with many columns as with two"
                (let [;; the only column, ID, is a key, which analysis does not sample
                      _    (ws.worktree.tu/exec! (:details database) "ALTER TABLE WS_A.PUBLIC__ORDERS ADD COLUMN C INT")
                      _    (complete-run! a-id database "ORDERS")
                      two  (ws.worktree.tu/statement-count #(complete-run! a-id database "ORDERS"))
                      _    (ws.worktree.tu/exec! (:details database)
                                                 (str "ALTER TABLE WS_A.PUBLIC__ORDERS ADD COLUMN ("
                                                      (apply str (interpose ", " (map #(str "C" % " INT") (range 40))))
                                                      ")"))
                      _    (complete-run! a-id database "ORDERS")
                      many (ws.worktree.tu/statement-count #(complete-run! a-id database "ORDERS"))]
                  (is (= two many))
                  (is (= 42 (count (columns a-id database "ORDERS"))))))
              (testing "deleting a worktree's records of a Database keeps those of its other Databases and of
                            other worktrees"
                (mdb/with-worktree-scope a-id
                  (table-workspace-copy/delete-copies-of-databases! [(:id database)]))
                (is (= {:tables 1 :fields 1} (copy-record-counts a-id)))
                (is (= {:tables 1 :fields 1} (copy-record-counts b-id))))
              (testing "and runs as many statements for a Database with many Fields as with few"
                (let [delete-statements #(mdb/with-worktree-scope b-id
                                           (t2/with-transaction [_conn nil {:rollback-only true}]
                                             (ws.worktree.tu/statement-count (fn []
                                                                               (table-workspace-copy/delete-copies-of-databases!
                                                                                [(:id database)])))))
                      few               (delete-statements)
                      wide-id           (t2/insert-returning-pk! :model/Table {:db_id (:id database) :schema "PUBLIC"
                                                                               :name "WIDE" :active true})]
                  ;; more Fields with no record than one statement takes ids
                  (doseq [batch (partition-all 2000 (range 10500))]
                    (t2/insert! :model/Field (for [i batch]
                                               {:table_id wide-id :name (str "F" i) :base_type :type/Integer
                                                :database_type "INTEGER"})))
                  (is (= few (delete-statements)))))
              (testing "a worktree reads its copy through the API"
                (is (= #{"ID"}
                       (set (map :name (:fields (mt/user-http-request
                                                 :crowberto :get 200
                                                 (format "table/%d/query_metadata" orders-id)
                                                 (worktree.tu/worktree-request-options b-id))))))))))))))))

(defn- do-with-committed-race-setup!
  "Call `f` with a Database and `n` worktrees, each of which has a workspace schema `WS_<i>` with the table that
  `(table-ddl i)` makes, remapped from `PUBLIC.RACE`. The rows are committed, so that threads with connections of their
  own see them, and deleted after."
  [n table-ddl f]
  (let [details {:db (str "mem:wtws_race_" (u/generate-nano-id) ";DB_CLOSE_DELAY=-1")}]
    (apply ws.worktree.tu/exec! details (mapcat (fn [i] [(format "CREATE SCHEMA WS_%d" i) (table-ddl i)]) (range n)))
    (mt/with-additional-premium-features #{:remote-sync}
      (mt/with-temporary-raw-setting-values [transforms-enabled "true"]
        (let [database     (t2/insert-returning-instance! :model/Database {:name    (str "race-" (u/generate-nano-id))
                                                                           :engine  :h2
                                                                           :details details})
              worktree-ids (mapv (fn [i] (t2/insert-returning-pk! :model/RemoteSyncWorktree
                                                                  {:branch (str "race-" i "-" (u/generate-nano-id))}))
                                 (range n))]
          (try
            (doseq [[i worktree-id] (map-indexed vector worktree-ids)]
              (ws.worktree.tu/own-workspace! worktree-id database (format "WS_%d" i))
              (ws.worktree.tu/remap! worktree-id database (format "WS_%d" i) "RACE"))
            (f database worktree-ids)
            (finally
              (t2/delete! :model/RemoteSyncWorktree :id [:in worktree-ids])
              (t2/delete! :model/Database :id (:id database))
              (ws.worktree.tu/exec! details "SHUTDOWN"))))))))

(defn- race!
  "Complete a run of the transform of `PUBLIC.RACE` in each worktree of `worktree-ids` at once, each on a thread of its
  own, and return the target Table id of each, or the exception it threw."
  [database worktree-ids]
  (let [start   (promise)
        results (mapv (fn [worktree-id]
                        (future
                          @start
                          (try
                            (:target_table_id (complete-run! worktree-id database "RACE"))
                            (catch Throwable e
                              (str (class e) ": " (ex-message e))))))
                      worktree-ids)]
    (deliver start true)
    (mapv #(deref % 120000 :timeout) results)))

(deftest concurrent-runs-record-one-shared-table-test
  (testing "runs in several worktrees that record the same new table at once"
    (doseq [[description table-ddl field-count]
            [["with the same columns"
              #(format "CREATE TABLE WS_%d.PUBLIC__RACE (ID INT, LABEL VARCHAR(10), N INT)" %)
              3]
             ["with partly different columns"
              #(format "CREATE TABLE WS_%d.PUBLIC__RACE (ID INT, SHARED INT, ONLY_%d INT)" % %)
              6]]]
      (testing description
        (do-with-committed-race-setup!
         4 table-ddl
         (fn [database worktree-ids]
           (let [results (race! database worktree-ids)]
             (testing "every run completes, with the one shared Table"
               (is (every? pos-int? results) (pr-str results))
               (is (= 1 (count (set results))) (pr-str results)))
             (is (= 1 (t2/count :model/Table :db_id (:id database) :name "RACE")))
             (is (= field-count (t2/count :model/Field :table_id (table-id database "RACE"))))
             (doseq [worktree-id worktree-ids]
               (is (= {:tables 1 :fields 3} (copy-record-counts worktree-id)))))))))))

(deftest a-field-found-by-name-has-the-values-of-the-copy-test
  (testing "a lookup of Fields by name gives the values that the worktree reads, also those beyond the name"
    (do-with-warehouse!
     ["CREATE TABLE PUBLIC.ORDERS (TOTAL VARCHAR(9))"
      "CREATE SCHEMA WS_A"
      "CREATE TABLE WS_A.PUBLIC__ORDERS (TOTAL INT)"]
     (fn [database]
       (sync/sync-database! (:id database))
       (worktree.tu/with-worktree [a-id]
         (ws.worktree.tu/own-workspace! a-id database "WS_A")
         (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
         (complete-run! a-id database "ORDERS")
         (let [field-ref [(:name database) "PUBLIC" "ORDERS" "TOTAL"]
               base-type (fn [worktree-id]
                           (mdb/with-worktree-scope worktree-id
                             (:base_type (get (protocol.app-db/field-rows-by-refs #{field-ref} [:id :base_type])
                                              field-ref))))]
           (is (= :type/Text (base-type mdb/default-worktree-id)))
           (is (= :type/Integer (base-type a-id)))))))))

(deftest a-renewed-copy-runs-a-fixed-number-of-statements-test
  (testing "a new id for the record of a copy costs as many statements with six columns as with two"
    (let [statements (fn [column-count]
                       (do-with-warehouse!
                        (let [column-ddl (str/join ", " (map #(str "C" % " INT") (range column-count)))]
                          [(format "CREATE TABLE PUBLIC.ORDERS (%s)" column-ddl)
                           "CREATE SCHEMA WS_A"
                           (format "CREATE TABLE WS_A.PUBLIC__ORDERS (%s)" column-ddl)])
                        (fn [database]
                          (sync/sync-database! (:id database))
                          (worktree.tu/with-worktree [a-id]
                            (ws.worktree.tu/own-workspace! a-id database "WS_A")
                            (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
                            (complete-run! a-id database "ORDERS")
                            (is (= {:tables 1 :fields column-count} (copy-record-counts a-id)))
                            (mdb/with-worktree-scope a-id
                              (let [table-id (table-id database "ORDERS")
                                    renew!   #(table-workspace-copy/renew-table-copy! table-id)]
                                (renew!)
                                (ws.worktree.tu/statement-count renew!)))))))]
      (is (= (statements 2) (statements 6))))))

(deftest a-copy-that-another-writer-records-first-test
  (testing "a run records its copy when another writer inserts a record of the same copy first"
    (do-with-warehouse!
     ["CREATE TABLE PUBLIC.ORDERS (ID INT)"
      "CREATE SCHEMA WS_A"
      "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EXTRA INT)"]
     (fn [database]
       (sync/sync-database! (:id database))
       (worktree.tu/with-worktree [a-id]
         (ws.worktree.tu/own-workspace! a-id database "WS_A")
         (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
         (let [delete! (mt/original-fn #'warehouse-schema.db/delete-workspace-copies-of-table!)
               raced?  (atom false)]
           (mt/with-dynamic-fn-redefs [warehouse-schema.db/delete-workspace-copies-of-table!
                                       (fn [table-id field-ids]
                                         (u/prog1 (delete! table-id field-ids)
                                           (when (compare-and-set! raced? false true)
                                             (warehouse-schema.db/insert-table-workspace-copies!
                                              [{:table_id table-id}]))))]
             (is (some? (:target_table_id (complete-run! a-id database "ORDERS")))))
           (is (true? @raced?))
           (is (= {:tables 1 :fields 2} (copy-record-counts a-id)))))))))

(defn- pending-jobs
  "The jobs that are to process the Card with `card-id`: `:analysis`, which finds its errors, and `:columns`, which
  derives its result metadata."
  [card-id]
  (cond-> #{}
    (deps.test/analysis-finding-pending? :card card-id) (conj :analysis)
    (deps.test/result-metadata-pending? card-id)        (conj :columns)))

(deftest a-changed-copy-marks-the-cards-that-read-it-test
  (testing "a card that reads a table is to be analyzed again after the columns of the table change"
    (mt/with-additional-premium-features #{:dependencies}
      (do-with-warehouse!
       ["CREATE TABLE PUBLIC.ORDERS (ID INT, EMAIL VARCHAR(40))"
        "CREATE SCHEMA WS_A"
        "CREATE SCHEMA WS_B"
        "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, EMAIL VARCHAR(40))"]
       (fn [database]
         (sync/sync-database! (:id database))
         (worktree.tu/with-worktree [a-id]
           (ws.worktree.tu/own-workspace! a-id database "WS_A")
           (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
           (complete-run! a-id database "ORDERS")
           (let [orders-id (table-id database "ORDERS")
                 ;; the jobs that are to process a card that reads ORDERS before, and after, `lose-column!`
                 pending   (fn [worktree-id lose-column!]
                             (mdb/with-worktree-scope worktree-id
                               (let [mp (lib-be/application-database-metadata-provider (:id database))]
                                 (mt/with-temp [:model/Card {card-id :id}
                                                {:dataset_query (lib/query mp (lib.metadata/table mp orders-id))}]
                                   (t2/insert! :model/Dependency {:from_entity_type :card  :from_entity_id card-id
                                                                  :to_entity_type   :table :to_entity_id   orders-id})
                                   (deps.test/record-analysis-finding-processed! :card card-id)
                                   (deps.test/record-result-metadata-processed! card-id)
                                   (let [before (pending-jobs card-id)]
                                     (lose-column!)
                                     [before (pending-jobs card-id)])))))]
             (doseq [[change change!] {"takes another schema" #(ws.worktree.tu/own-workspace! a-id database "WS_B")
                                       "is deleted"           #(ws/clear-current-workspace!)}]
               (testing (str "when the workspace of the worktree " change ", since it reads the production table again")
                 (is (= [#{} #{:analysis :columns}] (pending a-id change!)))
                 (ws.worktree.tu/own-workspace! a-id database "WS_A")
                 (ws.worktree.tu/remap! a-id database "WS_A" "ORDERS")
                 (complete-run! a-id database "ORDERS")))
             (testing "by a run in a worktree that has a copy of it"
               (is (= [#{} #{:analysis :columns}]
                      (pending a-id (fn []
                                      (ws.worktree.tu/exec! (:details database)
                                                            "ALTER TABLE WS_A.PUBLIC__ORDERS DROP COLUMN EMAIL")
                                      (complete-run! a-id database "ORDERS" :publish-events? true)
                                      (is (= {"ID" :type/Integer} (columns a-id database "ORDERS")))))))
               (testing "by a sync of the production table"
                 (is (= [#{} #{:analysis :columns}]
                        (pending mdb/default-worktree-id
                                 (fn []
                                   (ws.worktree.tu/exec! (:details database)
                                                         "ALTER TABLE PUBLIC.ORDERS DROP COLUMN EMAIL")
                                   (sync/sync-database! (:id database)))))))))))))))

(deftest a-metadata-edit-in-a-worktree-starts-no-sync-test
  (testing "an edit that has a production table synced starts a sync in the default worktree only, as no sync can be
            requested in another one"
    (do-with-warehouse!
     ["CREATE TABLE PUBLIC.ORDERS (ID INT, DETAILS JSON)"]
     (fn [database]
       (sync/sync-database! (:id database))
       (worktree.tu/with-worktree [a-id]
         (let [orders-id  (table-id database "ORDERS")
               table-url  (str "table/" orders-id)
               field-url  (str "field/" (t2/select-one-pk :model/Field :table_id orders-id :name "DETAILS"))
               synced     (atom [])
               request!   (fn [worktree-id [method url body]]
                            (mt/user-http-request :crowberto method 200 url
                                                  (worktree.tu/worktree-request-options worktree-id) body))]
           (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [task] (task))
                                       sync.sync/sync-table!   (fn [table & _] (swap! synced conj (:name table)))]
             (doseq [[edit prepare-request edit-request]
                     [["a Table is no longer hidden"
                       [:put table-url {:data_layer "hidden"}]
                       [:put table-url {:data_layer "final"}]]
                      ["Tables are no longer hidden, by a bulk edit"
                       [:put table-url {:data_layer "hidden"}]
                       [:post "data-studio/table/edit" {:table_ids [orders-id] :data_layer "final"}]]
                      ["the JSON of a Field is unfolded"
                       [:put field-url {:json_unfolding false}]
                       [:put field-url {:json_unfolding true}]]]
                     [where worktree-id expected] [["in the default worktree" mdb/default-worktree-id ["ORDERS"]]
                                                   ["in another worktree"     a-id                    []]]]
               (testing (str edit " " where)
                 (request! worktree-id prepare-request)
                 (reset! synced [])
                 (request! worktree-id edit-request)
                 (is (= expected @synced)))))))))))

(deftest columns-of-a-copied-field-test
  (testing "a worktree sees its copy's value of each column that a copy record has, where production has another one"
    (mt/with-temp [:model/Database {db-id :id}      {}
                   :model/Table    {table-id :id}   {:db_id db-id :active true}
                   :model/Field    {target :id}     {:table_id table-id :name "TARGET" :base_type :type/Integer}
                   :model/Field    {own-target :id} {:table_id table-id :name "OWN_TARGET" :base_type :type/Integer}
                   :model/Field    {field-id :id}   {:table_id              table-id
                                                     :name                  "F"
                                                     :base_type             :type/Text
                                                     :effective_type        :type/DateTime
                                                     :coercion_strategy     :Coercion/ISO8601->DateTime
                                                     :database_type         "VARCHAR"
                                                     :database_position     1
                                                     :database_is_generated true
                                                     :database_partitioned  true
                                                     :fk_target_field_id    target}
                   :model/Field    {nested-id :id}  {:table_id table-id :name "N" :parent_id field-id
                                                     :base_type :type/Text :active true}]
      (worktree.tu/with-worktree [worktree-id]
        (mdb/with-worktree-scope worktree-id
          (t2/insert! :model/TableWorkspaceCopy {:table_id table-id})
          (t2/insert! :model/FieldWorkspaceCopy {:field_id              field-id
                                                 :name                  "F"
                                                 :base_type             :type/Integer
                                                 :database_type         "INT"
                                                 :database_position     4
                                                 :database_is_generated false
                                                 :database_partitioned  false})
          (t2/insert! :model/FieldUserSettings {:field_id               field-id
                                                :fk_target_field_id     own-target
                                                :fk_target_field_id_set true})
          (is (=? {:effective_type        :type/Integer
                   :coercion_strategy     nil
                   :database_type         "INT"
                   :database_position     4
                   :database_is_generated false
                   :database_partitioned  false
                   :fk_target_field_id    own-target}
                  (t2/select-one :model/Field :id field-id)))
          (testing "and a nested Field stays active as the shared row says"
            (is (true? (t2/select-one-fn :active :model/Field :id nested-id)))))))))

(deftest a-workspace-instance-syncs-only-its-own-workspace-schema-test
  (testing "on an instance that is a workspace, sync takes the instance's own workspace schema and no other one"
    (ws.worktree.tu/do-with-warehouse!
     ["CREATE TABLE PUBLIC.ORDERS (ID INT)" "CREATE SCHEMA \"mb__isolation_a\"" "CREATE SCHEMA \"mb__isolation_main\""
      "CREATE TABLE \"mb__isolation_a\".PUBLIC__ORDERS (ID INT)"
      "CREATE TABLE \"mb__isolation_main\".OWN (ID INT)"]
     (fn [database]
       (let [tables    (fn []
                         (sync/sync-database! (:id database))
                         (t2/select-fn-set (juxt :schema :name) :model/Table :db_id (:id database) :active true))
             instance! #(ws/set-instance-workspace! {(:id database) %})]
         (try
           (instance! "mb__isolation_main")
           (worktree.tu/with-worktree [worktree-id]
             (ws.worktree.tu/own-workspace! worktree-id database "mb__isolation_a")
             (ws.worktree.tu/remap! worktree-id database "mb__isolation_a" "ORDERS")
             (is (= #{["PUBLIC" "ORDERS"] ["mb__isolation_main" "OWN"]} (tables)))
             (testing "nor the one that a worktree left its copies in"
               (mdb/with-worktree-scope worktree-id (ws/clear-current-workspace!))
               (is (= #{["PUBLIC" "ORDERS"] ["mb__isolation_main" "OWN"]} (tables)))))
           (testing "an instance whose own schema has another name syncs none"
             (instance! "WS_MAIN")
             (is (= #{["PUBLIC" "ORDERS"]} (tables))))
           (finally
             (ws/clear-current-workspace!))))))))
