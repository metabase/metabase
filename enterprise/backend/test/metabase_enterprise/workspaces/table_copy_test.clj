(ns metabase-enterprise.workspaces.table-copy-test
  "What a run does with the copy of a table that it wrote into a workspace: plain sync describes and analyzes the copy
  as a Table of its own, the run links the remapping to it, and readers then see the copy in the place of the table,
  whose stored rows do not change but for an inactive Field for each column that only the copy has."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.models.table-remapping :as table-remapping]
   [metabase-enterprise.workspaces.table-copy :as ws.table-copy]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase-enterprise.workspaces.test-util :as workspaces.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.events.impl :as events.impl]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.query-processor.middleware.cache :as qp.cache]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.core :as sync]
   [metabase.sync.db :as sync.db]
   [metabase.sync.sync-metadata.tables :as sync-metadata.tables]
   [metabase.sync.updates :as sync.updates]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.models.table :as table]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      ;; the default worktree follows remappings only in workspace mode
      (workspaces.tu/with-workspace-mode
        (thunk)))))

(def ^:private warehouse
  "A production table, and a copy of it with another range, no keys, a retyped column, and columns of its own."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, TOTAL INT DEFAULT 7 NOT NULL,
                                CREATED_AT TIMESTAMP, EMAIL VARCHAR(40))"
   "INSERT INTO PUBLIC.ORDERS (TOTAL, CREATED_AT, EMAIL)
    SELECT X, TIMESTAMP '2024-01-01 00:00:00', 'user' || X || '@example.com' FROM SYSTEM_RANGE(1, 100)"
   "CREATE SCHEMA \"mb__isolation_ws\""
   "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, TOTAL INT, CREATED_AT VARCHAR(20), EMAIL VARCHAR(40), SCORE INT,
                                    SEGMENT VARCHAR(10), NOTE VARCHAR(100), LATITUDE DOUBLE PRECISION)"
   "INSERT INTO \"mb__isolation_ws\".PUBLIC__ORDERS
    SELECT X, 1000 + X, 'day ' || X, 'user' || X || '@example.com', 10 * X,
           CASE WHEN MOD(X, 2) = 0 THEN 'even' ELSE 'odd' END, REPEAT('n', 80) || X, 45.5
    FROM SYSTEM_RANGE(1, 100)"])

(defn- fields
  "The Fields of the Table with `table-id` by name, as this thread reads them."
  [table-id]
  (t2/select-fn->fn :name identity :model/Field :table_id table-id))

(defn- stored-fields
  "The stored Fields of the Table with `table-id` by name."
  [table-id]
  (mdb/with-stored-rows-scope (fields table-id)))

(defn- columns
  "The active columns of the Table with `table-id`, as `{name base-type}`."
  [table-id]
  (t2/select-fn->fn :name :base_type :model/Field :table_id table-id :active true))

(defmacro ^:private with-copy-rows
  "Run `body` reading and writing the stored rows of the copies of the default worktree."
  [& body]
  `(mdb/with-copy-rows-scope mdb/default-worktree-id ~@body))

(defn- raw-tables
  "The rows of the Tables with `table-ids`, of targets and of copies, as they are stored, by id."
  [table-ids]
  (mdb/with-all-worktrees-scope
    (t2/select-pk->fn identity (t2/table-name :model/Table) :id [:in table-ids])))

(defn- copy-worktrees
  "The worktree of each Table row of `database` that is the row of a copy, by Table id."
  [database]
  (mdb/with-all-worktrees-scope
    (t2/select-pk->fn :remapping_worktree_id (t2/table-name :model/Table)
                      :db_id (:id database) :remapping_worktree_id [:not= nil])))

(defn- ids
  "The ids of `fields`, a map of Fields by name."
  [fields]
  (update-vals fields :id))

(defn- value-range [field]
  ((juxt :min :max) (get-in field [:fingerprint :type :type/Number])))

;;; -------------------------------------------------- What a run links --------------------------------------------------

(deftest a-table-that-only-the-copy-has-test
  (testing "a table that production lacks is listed with the copy's columns; its stored row and those of its columns
            are inactive, and the copy has rows of its own, with the names of the table, that no reader lists"
    (copy.tu/do-with-warehouse!
     ["CREATE SCHEMA \"mb__isolation_ws\""
      "CREATE TABLE \"mb__isolation_ws\".PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10))"]
     (fn [database]
       (copy.tu/remap! database "NEW_ONE")
       (let [{table-id :id} (copy.tu/sync-copy! database "NEW_ONE")
             copy-id        (copy.tu/copy-table-id database "NEW_ONE")]
         (is (=? {:schema "PUBLIC", :name "NEW_ONE", :active true} (t2/select-one :model/Table :id table-id)))
         (is (= {"ID" :type/Integer "EXTRA" :type/Text} (columns table-id)))
         (is (= #{"NEW_ONE"} (t2/select-fn-set :name :model/Table :db_id (:id database))))
         (testing "each column has the id of the stored Field of the table, not of the copy"
           (is (= (ids (stored-fields table-id)) (ids (fields table-id)))))
         (mdb/with-stored-rows-scope
           (is (false? (t2/select-one-fn :active :model/Table :id table-id)))
           (is (= {"ID" false "EXTRA" false} (update-vals (fields table-id) :active)))
           (testing "the stored rows that describe the warehouse have no row of the copy"
             (is (= #{table-id} (t2/select-pks-set :model/Table :db_id (:id database))))
             (is (nil? (t2/select-one :model/Table :id copy-id)))))
         (with-copy-rows
           (is (=? {:schema "PUBLIC", :name "NEW_ONE", :active true} (t2/select-one :model/Table :id copy-id)))
           (is (= #{copy-id} (t2/select-pks-set :model/Table :db_id (:id database))))
           (is (= {"ID" :type/Integer "EXTRA" :type/Text} (columns copy-id))))
         (testing "the row of the copy names its worktree and the table, and no place in the warehouse"
           (is (=? {:schema                    "PUBLIC"
                    :name                      "NEW_ONE"
                    :remapping_worktree_id     mdb/default-worktree-id
                    :remapping_target_table_id table-id}
                   (get (raw-tables [copy-id]) copy-id)))))))))

(deftest a-run-changes-no-existing-stored-row-of-the-table-test
  (copy.tu/do-with-warehouse!
   warehouse
   (fn [database]
     (sync/sync-database! (:id database))
     (copy.tu/remap! database "ORDERS")
     (let [table-id            (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")
           stored              #(mdb/with-stored-rows-scope
                                  [(t2/select-one :model/Table :id table-id)
                                   (t2/select :model/Field :table_id table-id {:order-by [[:id :asc]]})])
           [table production]  (stored)]
       (copy.tu/sync-copy! database "ORDERS")
       (let [[table-after fields-after] (stored)
             [kept added]               (split-at (count production) fields-after)]
         (testing "the first run leaves the stored rows as they are"
           (is (= table table-after))
           (is (= production kept)))
         (testing "and adds an inactive Field for each column that only the copy has"
           (is (= {"SCORE" false, "SEGMENT" false, "NOTE" false, "LATITUDE" false}
                  (into {} (map (juxt :name :active)) added))))
         (testing "a later run changes no stored row"
           (copy.tu/sync-copy! database "ORDERS")
           (is (= [table-after fields-after] (stored)))))
       (testing "premise: the copy has columns and values of its own"
         (is (contains? (columns table-id) "SCORE"))
         (is (= [1001.0 1100.0] (value-range (get (fields table-id) "TOTAL")))))))))

(deftest a-deleted-remapping-leaves-the-inactive-fields-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [shown (ids (fields table-id))]
       (ws.table-remapping/clear-mappings-for-db! (:id database))
       (testing "after the delete of its remapping the table has production's columns again, and the Fields of the
                 columns that only the copy had stay, inactive"
         (is (= #{"ID" "TOTAL" "CREATED_AT" "EMAIL"} (set (keys (columns table-id)))))
         (is (= {} (copy-worktrees database)) "the rows of the copy are deleted")
         (is (= shown (ids (stored-fields table-id))))
         (is (= {"SCORE" false, "SEGMENT" false, "NOTE" false, "LATITUDE" false}
                (update-vals (select-keys (fields table-id) ["SCORE" "SEGMENT" "NOTE" "LATITUDE"]) :active))))
       (testing "a later run shows the columns under the same ids"
         (copy.tu/remap! database "ORDERS")
         (copy.tu/sync-copy! database "ORDERS")
         (is (= shown (ids (fields table-id))))
         (is (contains? (columns table-id) "SCORE")))))))

(deftest a-column-that-production-gets-later-keeps-its-id-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [score-id (:id (get (fields table-id) "SCORE"))]
       (ws.table-remapping/clear-mappings-for-db! (:id database))
       (testing "premise: with no copy, the table has no such column"
         (is (not (contains? (columns table-id) "SCORE"))))
       (copy.tu/exec! (:details database) "ALTER TABLE PUBLIC.ORDERS ADD COLUMN SCORE INT")
       (sync/sync-database! (:id database))
       (testing "sync finds the column that production got as the Field that the run inserted"
         (is (=? {:id score-id, :active true} (get (fields table-id) "SCORE"))))))))

(deftest a-column-that-only-the-target-has-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, GONE VARCHAR(5))"
    "CREATE SCHEMA \"mb__isolation_ws\""
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT)"]
   "ORDERS"
   (fn [database table-id]
     (let [gone-id    (:id (get (stored-fields table-id) "GONE"))
           copy-id    (copy.tu/copy-table-id database "ORDERS")
           copy-gone  #(with-copy-rows
                         (t2/select-one [:metabase_field :id :active :remapping_target_field_id]
                                        :table_id copy-id :name "GONE"))
           sync-copy! #(with-copy-rows (sync/sync-table! (t2/select-one :model/Table :id copy-id)))
           x-gone-id  (:id (copy-gone))]
       (testing "the copy has an inactive Field for the column, which stands in for the Field of the table"
         (is (=? {:active false, :remapping_target_field_id gone-id} (copy-gone))))
       (testing "a reader gets the Field of the table, inactive, and the stored row stays active"
         (is (=? {:id gone-id, :active false} (get (fields table-id) "GONE")))
         (is (true? (:active (get (stored-fields table-id) "GONE")))))
       (testing "a later sync of the copy leaves that Field inactive"
         (sync-copy!)
         (is (=? {:id x-gone-id, :active false, :remapping_target_field_id gone-id} (copy-gone)))
         (is (false? (:active (get (fields table-id) "GONE")))))
       (testing "and makes the same row active once the copy has the column"
         (copy.tu/exec! (:details database) "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN GONE VARCHAR(5)")
         (sync-copy!)
         (is (=? {:id x-gone-id, :active true, :remapping_target_field_id gone-id} (copy-gone)))
         (is (=? {:id gone-id, :active true} (get (fields table-id) "GONE"))))))))

(deftest copy-columns-match-fields-as-sync-matches-them-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, \"Total\" INT)"
    "CREATE SCHEMA \"mb__isolation_ws\""
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, \"total\" VARCHAR(9))"]
   "ORDERS"
   (fn [_database table-id]
     (testing "a column whose name differs from the Field's in case is, as for sync, the column of that Field: the run
               stores no other Field for it, and a reader gets the Field with the type that the copy has"
       (is (= {"ID" :type/Integer, "Total" :type/Text} (columns table-id)))
       (is (= {"ID" :type/Integer, "Total" :type/Integer} (update-vals (stored-fields table-id) :base_type)))))))

(deftest a-copy-column-is-the-column-of-the-active-field-test
  (doseq [[retired active age] [["Total" "total" "newer"]
                                ["total" "Total" "older"]]]
    (testing (str "a column whose name differs in case from those of an active Field and of a retired Field, the " age
                  " of the two, is, as for sync, the column of the active Field")
      (copy.tu/do-with-warehouse!
       ["CREATE TABLE PUBLIC.ORDERS (ID INT, \"total\" INT, \"Total\" INT)"
        "CREATE SCHEMA \"mb__isolation_ws\""
        "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT, TOTAL VARCHAR(9))"]
       (fn [database]
         (sync/sync-database! (:id database))
         (let [table-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")]
           ;; a sync keeps both Fields while the table has a column of either name, so retire one here
           (is (= 1 (t2/update! :model/Field :table_id table-id :name retired {:active false})))
           (copy.tu/remap! database "ORDERS")
           (copy.tu/sync-copy! database "ORDERS")
           (is (= {"ID" :type/Integer, active :type/Text} (columns table-id)))))))))

(deftest a-run-with-no-remapping-links-no-copy-test
  (copy.tu/do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
    "CREATE SCHEMA \"mb__isolation_ws\""
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10))"]
   (fn [database]
     (testing "with no remapping, as when a schema change deleted it during the run, readers read production"
       (is (nil? (copy.tu/sync-copy! database "ORDERS")))
       (is (nil? (copy.tu/sync-copy! database "NEW_ONE")))
       (is (= {} (copy-worktrees database)))
       (is (not (t2/exists? :model/Table :db_id (:id database)))))
     (testing "with a remapping to a copy that the warehouse lacks, nothing is linked"
       (copy.tu/remap! database "ORDERS")
       (is (nil? (copy.tu/sync-copy! database "ORDERS")))
       (is (nil? (copy.tu/copy-table-id database "ORDERS")))
       (is (= {} (copy-worktrees database)))))))

(deftest concurrent-inserts-of-the-stored-rows-test
  (copy.tu/do-with-warehouse!
   ["CREATE SCHEMA \"mb__isolation_ws\""
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10), MORE INT)"]
   (fn [database]
     (copy.tu/remap! database "NEW_ONE")
     (let [raced          (atom #{})
           once!          (fn [what f] (when-not (contains? (first (swap-vals! raced conj what)) what) (f)))
           find-table     (mt/original-fn #'sync.db/table-by-schema-and-name)
           ;; the Table of the target and that of its copy have one name
           table-of       #(if (mdb/copy-rows-scope?) :copy :target)
           create-fields! (mt/original-fn #'sync.updates/create-fields!)]
       (mt/with-dynamic-fn-redefs
         [sync.db/table-by-schema-and-name
          (fn [database-id schema table-name]
            (u/prog1 (find-table database-id schema table-name)
              (once! (table-of) #(sync-metadata.tables/create-table! (driver.u/lib-database (:id database))
                                                                     {:schema schema :name table-name}))))
          sync.updates/create-fields!
          (fn [rows]
            ;; only the Fields that a run inserts for the table are inactive; another writer inserts that of EXTRA
            (when (and (false? (:active (first rows))) (= :target (table-of)))
              (once! :field #(create-fields! (filter (comp #{"EXTRA"} :name) rows))))
            (create-fields! rows))]
         (let [{table-id :id} (copy.tu/sync-copy! database "NEW_ONE")]
           (testing "a run links its copy when another writer inserts the Table of the target or of the copy, or a
                     Field of the target, first"
             (is (= #{:target :copy :field} @raced))
             (is (= [mdb/default-worktree-id] (vals (copy-worktrees database))) "the copy has one row")
             (is (= 1 (mdb/with-stored-rows-scope (t2/count :model/Table :db_id (:id database) :name "NEW_ONE")))
                 "and so has the table")
             (is (= {"ID" :type/Integer "EXTRA" :type/Text "MORE" :type/Integer} (columns table-id)))
             (is (= #{"ID" "EXTRA" "MORE"} (set (keys (stored-fields table-id))))))))))))

(deftest ^:synchronized a-failed-sync-leaves-the-copy-that-another-sync-links-test
  ;; two threads, each with a connection of its own, on rows that both can read
  (mt/test-helpers-set-global-values!
    (copy.tu/do-with-warehouse!
     warehouse
     (fn [database]
       (sync/sync-database! (:id database))
       (copy.tu/remap! database "ORDERS")
       (let [table-id    (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")
             sync-table! (mt/original-fn #'sync/sync-table!)
             link!       (mt/original-fn #'table-remapping/link-table-remappings!)
             delete!     (mt/original-fn #'table/delete-tables!)
             ;; The step after the start and a run sync the copy at once, and the sync of the run fails: after the step
             ;; linked, or with `before-the-link?` once the step is about to link. Each wait ends after ten seconds,
             ;; for code in which one sync waits for the other.
             two-syncs!  (fn [before-the-link?]
                           (let [run-thread (promise)
                                 run?       #(and (realized? run-thread)
                                                  (identical? (Thread/currentThread) @run-thread))
                                 at-link    (promise)
                                 run-read   (promise)
                                 linked     (promise)
                                 failed     (promise)]
                             (mt/with-dynamic-fn-redefs [sync/sync-table!
                                                         (fn [table]
                                                           (sync-table! table)
                                                           (when (run?)
                                                             (deliver failed true)
                                                             (throw (ex-info "The warehouse does not answer" {}))))
                                                         table-remapping/link-table-remappings!
                                                         (fn [links]
                                                           (deliver at-link true)
                                                           (when before-the-link?
                                                             ;; until the run has read which copies are linked
                                                             (deref run-read 10000 nil))
                                                           (link! links)
                                                           (deliver linked true)
                                                           nil)
                                                         table/delete-tables!
                                                         (fn [ids]
                                                           (when (run?)
                                                             (deliver run-read true)
                                                             (deref linked 10000 nil))
                                                           (delete! ids))]
                               (let [step (future
                                            (try
                                              (ws.table-copy/sync-unlinked-copies!)
                                              (finally
                                                (deliver linked true))))
                                     _    (if before-the-link?
                                            (is (true? (deref at-link 60000 false))
                                                "premise: the step synced the copy, and is about to link it")
                                            (is (nil? (deref step 60000 :running))
                                                "premise: the step ended"))
                                     run  (future
                                            (deliver run-thread (Thread/currentThread))
                                            (try
                                              (ws.table-copy/sync-run-copy! (driver.u/lib-database (:id database))
                                                                            {:schema "PUBLIC" :name "ORDERS"})
                                              (finally
                                                (deliver run-read true))))]
                                 (is (nil? (deref step 60000 :running)) "premise: the step ended")
                                 (is (nil? (deref run 60000 :running)) "premise: the sync of the run linked nothing")
                                 (is (realized? failed) "premise: the sync of the run failed")))))
             linked?     (fn []
                           (is (=? [{:from_table_id table-id, :to_table_id pos-int?}]
                                   (t2/select :table_remapping :database_id (:id database)))
                               "the remapping is linked")
                           (is (= [mdb/default-worktree-id] (vals (copy-worktrees database))) "the copy has its row")
                           (is (contains? (columns table-id) "SCORE") "a reader gets the columns of the copy"))]
         (try
           (testing "a sync of a copy that fails after another sync linked the copy leaves it linked"
             (two-syncs! false)
             (linked?))
           (ws.table-remapping/clear-mappings-for-db! (:id database))
           (copy.tu/remap! database "ORDERS")
           (testing "premise: the copy is not linked, and has no rows"
             (is (nil? (copy.tu/copy-table-id database "ORDERS")))
             (is (= {} (copy-worktrees database))))
           (testing "a sync of a copy that fails while another sync is about to link the copy leaves it linked"
             (two-syncs! true)
             (linked?))
           (finally
             (ws.table-remapping/clear-mappings-for-db! (:id database)))))))))

(deftest flags-of-a-copy-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [_database table-id]
     (testing "the stored rows have the keys and defaults of the production table"
       (is (=? {"ID"    {:database_is_pk true :database_is_auto_increment true}
                "TOTAL" {:database_default "7"}}
               (stored-fields table-id))))
     (testing "readers see that the copy has none"
       (is (=? {"ID"    {:database_is_pk not :database_is_nullable true :database_is_auto_increment false}
                "TOTAL" {:database_default nil :database_required false}}
               (fields table-id)))))))

(deftest coercions-of-a-copied-field-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (SAME VARCHAR(30), RETYPED VARCHAR(30))"
    "CREATE SCHEMA \"mb__isolation_ws\""
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (SAME VARCHAR(30), RETYPED TIMESTAMP)"]
   "ORDERS"
   (fn [_database table-id]
     (let [coerced {:effective_type :type/DateTime :coercion_strategy :Coercion/ISO8601->DateTime}]
       (doseq [[_ {field-id :id}] (stored-fields table-id)]
         (t2/update! :model/Field :id field-id coerced))
       (testing "a column with the production type keeps the production coercion"
         (is (=? (assoc coerced :base_type :type/Text) (get (fields table-id) "SAME"))))
       (testing "a column with another type has that type and no coercion"
         (is (=? {:base_type :type/DateTime :effective_type :type/DateTime :coercion_strategy nil}
                 (get (fields table-id) "RETYPED"))))))))

;;; ------------------------------------------------------- Sync -------------------------------------------------------

(deftest sync-archives-no-linked-table-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT)"
    "CREATE SCHEMA \"mb__isolation_ws\""
    "CREATE TABLE \"mb__isolation_ws\".PUBLIC__ORDERS (ID INT)"]
   "ORDERS"
   (fn [database table-id]
     (let [copy-id  (copy.tu/copy-table-id database "ORDERS")
           archive! #(mdb/with-stored-rows-scope
                       (#'sync-metadata.tables/archive-tables! (driver.u/lib-database (:id database))))
           old      (.minusDays (java.time.OffsetDateTime/now) 15)
           retire!  (fn [id]
                      (t2/update! :model/Table :id id {:active false})
                      (t2/update! :model/Table :id id {:deactivated_at old}))
           archived #(update-vals (raw-tables [table-id copy-id]) :archived_at)]
       (mdb/with-stored-rows-scope (retire! table-id))
       (with-copy-rows (retire! copy-id))
       (testing "premise: both rows are old enough to archive"
         (is (= {table-id false, copy-id false} (update-vals (raw-tables [table-id copy-id]) :active))))
       (testing "neither a Table that readers see a copy of nor the Table of the copy is archived, whatever time ago
                 the warehouse lost them"
         (archive!)
         (is (= {table-id nil, copy-id nil} (archived))))
       (testing "and the Table is archived once the remapping is gone, which deletes the Table of the copy"
         (ws.table-remapping/clear-mappings-for-db! (:id database))
         (mdb/with-stored-rows-scope
           (t2/update! :model/Table :id table-id {:deactivated_at old}))
         (archive!)
         (is (=? {table-id some?} (archived)))
         (is (= [table-id] (keys (archived)))))))))

(deftest a-full-sync-keeps-a-table-that-only-a-copy-has-test
  (testing "a full sync, whose list of warehouse tables has neither the copy nor a table of the name, keeps a linked
            copy, and the stored row of its table stays inactive: the warehouse has no such table"
    (copy.tu/do-with-warehouse!
     ["CREATE TABLE PUBLIC.PEOPLE (ID INT)"
      "CREATE SCHEMA \"mb__isolation_ws\""
      "CREATE TABLE \"mb__isolation_ws\".PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10))"]
     (fn [database]
       (copy.tu/remap! database "NEW_ONE")
       (let [{table-id :id} (copy.tu/sync-copy! database "NEW_ONE")
             copy-id        (copy.tu/copy-table-id database "NEW_ONE")]
         (sync/sync-database! (:id database))
         (is (= {table-id false, copy-id true} (update-vals (raw-tables [table-id copy-id]) :active)))
         (testing "the default worktree lists the table, with the columns of the copy"
           (is (= #{"NEW_ONE" "PEOPLE"} (t2/select-fn-set :name :model/Table :db_id (:id database) :active true)))
           (is (= {"ID" :type/Integer "EXTRA" :type/Text} (columns table-id))))))))
  (testing "a full sync retires the stored row of a table that the warehouse had once and has now only as the copy of
            another worktree, and that worktree goes on reading the copy"
    (copy.tu/do-with-warehouse!
     ["CREATE TABLE PUBLIC.PEOPLE (ID INT)"
      "CREATE SCHEMA \"mb__isolation_ws\""
      "CREATE TABLE \"mb__isolation_ws\".PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10))"]
     (fn [database]
       (mt/with-temp [:model/RemoteSyncWorktree {w :id} {:branch "copies"}]
         (let [{table-id :id} (mdb/with-worktree-scope w
                                (copy.tu/remap! database "NEW_ONE")
                                (copy.tu/sync-copy! database "NEW_ONE"))
               copy-id        (mdb/with-worktree-scope w (copy.tu/copy-table-id database "NEW_ONE"))
               ;; a table that sync has seen: sync retires only an active Table
               _              (mdb/with-stored-rows-scope (t2/update! :model/Table :id table-id {:active true}))
               rows           #(update-vals (raw-tables [table-id copy-id]) (juxt :active :remapping_worktree_id))]
           (sync/sync-database! (:id database))
           (is (= {table-id [false nil], copy-id [true w]} (rows)))
           (testing "the worktree lists the table, with the columns of the copy"
             (is (= #{"NEW_ONE" "PEOPLE"}
                    (mdb/with-worktree-scope w
                      (t2/select-fn-set :name :model/Table :db_id (:id database) :active true))))
             (is (= {"ID" :type/Integer "EXTRA" :type/Text} (mdb/with-worktree-scope w (columns table-id)))))))))))

(deftest a-full-sync-writes-no-row-of-a-copy-test
  (testing "a full sync of the Database, and a sync of the Table in the scope of the stored rows, change no column of
            the rows of a copy, also when the warehouse table of the name differs from the copy"
    (copy.tu/do-with-copied-table!
     warehouse "ORDERS"
     (fn [database table-id]
       (let [copy-id   (copy.tu/copy-table-id database "ORDERS")
             copy-rows (fn []
                         (mdb/with-all-worktrees-scope
                           {:table  (t2/select-one (t2/table-name :model/Table) :id copy-id)
                            :fields (t2/select (t2/table-name :model/Field) :table_id copy-id {:order-by [[:id :asc]]})
                            :values (t2/select-fn->fn :field_id :values :model/FieldValues
                                                      :field_id [:in (t2/select-pks-vec (t2/table-name :model/Field)
                                                                                        :table_id copy-id)])}))
             before    (copy-rows)]
         (testing "premise: the copy has a row of its own, with columns that the table lacks"
           (is (=? {:name "ORDERS", :active true} (:table before)))
           (is (contains? (into #{} (map :name) (:fields before)) "SCORE")))
         (sync/sync-database! (:id database))
         (is (= before (copy-rows)))
         (sync/sync-table! (mdb/with-stored-rows-scope (t2/select-one :model/Table :id table-id)))
         (is (= before (copy-rows)))
         (testing "control: a sync of the copy writes its rows"
           (copy.tu/exec! (:details database) "ALTER TABLE \"mb__isolation_ws\".PUBLIC__ORDERS ADD COLUMN LATER INT")
           (copy.tu/sync-copy! database "ORDERS")
           (is (contains? (into #{} (map :name) (:fields (copy-rows))) "LATER"))))))))

(deftest a-full-sync-keeps-the-ids-of-the-columns-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [shown (ids (fields table-id))]
       (testing "premise: the copy has columns of its own"
         (is (contains? shown "SCORE")))
       (testing "after a full sync, a reader gets each column, also one that only the copy has, under the same id"
         (sync/sync-database! (:id database))
         (is (= shown (ids (fields table-id))))
         (is (= (set (keys shown)) (set (keys (columns table-id))))))))))

;;; ----------------------------------------------------- Analysis -----------------------------------------------------

(deftest fingerprints-describe-the-copy-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (testing "a column that production also has shows the range of the copy, and its stored row that of production"
       (is (= [1001.0 1100.0] (value-range (get (fields table-id) "TOTAL"))))
       (is (= [1.0 100.0] (value-range (get (stored-fields table-id) "TOTAL")))))
     (testing "a numeric column that only the copy has can be binned"
       (let [mp    (lib-be/application-database-metadata-provider (:id database))
             score (lib.metadata/field mp (:id (get (fields table-id) "SCORE")))]
         (is (= 100
                (->> (-> (lib/query mp (lib.metadata/table mp table-id))
                         (lib/aggregate (lib/count))
                         (lib/breakout (lib/with-binning score {:strategy :default})))
                     qp/process-query
                     mt/rows
                     (transduce (map last) +))))))
     (testing "analysis of the copy is finished"
       (is (every? :last_analyzed (vals (select-keys (fields table-id) ["TOTAL" "SCORE" "SEGMENT"])))))
     (testing "another worktree, which has no copy, reads the range of production"
       (worktree.tu/with-worktree [worktree-id]
         (is (= [1.0 100.0] (value-range (get (mdb/with-worktree-scope worktree-id (fields table-id)) "TOTAL")))))))))

(deftest a-sampler-gets-the-place-of-the-copy-test
  (testing "a driver that samples a table by its schema and name, with no query to remap, gets those of the copy"
    (copy.tu/do-with-warehouse!
     warehouse
     (fn [database]
       (copy.tu/remap! database "ORDERS")
       (let [sampled   (atom [])
             sample    (mt/original-fn #'table-rows-sample/table-rows-sample)
             places-of (fn [thunk]
                         (reset! sampled [])
                         (mt/with-dynamic-fn-redefs [table-rows-sample/table-rows-sample
                                                     (fn [table & args]
                                                       (swap! sampled conj ((juxt :schema :name) table))
                                                       (apply sample table args))]
                           (thunk))
                         (distinct @sampled))
             table-id  (atom nil)]
         (is (= [["mb__isolation_ws" "PUBLIC__ORDERS"]]
                (places-of #(reset! table-id (:id (copy.tu/sync-copy! database "ORDERS"))))))
         (is (= [["mb__isolation_ws" "PUBLIC__ORDERS"]]
                (places-of #(workspaces/call-refingerprinting-field (get (fields @table-id) "TOTAL")
                                                                    (fn [] (throw (ex-info "Not the copy" {}))))))))))))

(deftest semantic-types-of-a-copy-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [semantic-type #(:semantic_type (get (fields table-id) %))
           stored-type   #(:semantic_type (get (stored-fields table-id) %))
           edit!         #(mt/user-http-request :crowberto :put 200 (str "field/" (:id (get (fields table-id) %1)))
                                                {:semantic_type %2})]
       (testing "a column with production's type keeps production's semantic type"
         (is (= :type/Email (semantic-type "EMAIL"))))
       (testing "a retyped column does not have production's"
         (is (= :type/CreationTimestamp (stored-type "CREATED_AT")))
         (is (not= :type/CreationTimestamp (semantic-type "CREATED_AT"))))
       (testing "a column that only the copy has gets an inferred one, which the inactive stored row of the table lacks"
         (is (= [:type/Category :type/Latitude] (map semantic-type ["SEGMENT" "LATITUDE"])))
         (is (=? [{:active false, :semantic_type nil} {:active false, :semantic_type nil}]
                 (map #(get (stored-fields table-id) %) ["SEGMENT" "LATITUDE"]))))
       (testing "the one that a person sets wins, none included, also after another run"
         (edit! "EMAIL" nil)
         (copy.tu/sync-copy! database "ORDERS")
         (is (nil? (semantic-type "EMAIL")))
         (edit! "EMAIL" "type/City")
         (copy.tu/sync-copy! database "ORDERS")
         (is (= :type/City (semantic-type "EMAIL"))))
       (testing "also on a column that only the copy has"
         (edit! "SEGMENT" "type/City")
         (copy.tu/sync-copy! database "ORDERS")
         (is (= :type/City (semantic-type "SEGMENT"))))))))

(deftest widgets-and-scores-of-a-copy-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [_database table-id]
     (let [copied (fields table-id)
           stored (stored-fields table-id)]
       (testing "a text column that only the copy has, or that the copy retyped, gets a list of its values"
         (is (= :auto-list (:has_field_values (get copied "SEGMENT"))))
         (is (= :auto-list (:has_field_values (get copied "CREATED_AT"))))
         (is (nil? (:has_field_values (get stored "CREATED_AT")))))
       (testing "long text is marked as not for display"
         (is (false? (:preview_display (get copied "NOTE")))))
       (testing "a column has an interestingness score of what its readers read"
         (is (number? (:dimension_interestingness (get copied "SCORE")))))))))

(deftest a-failed-analysis-does-not-fail-the-run-test
  (copy.tu/do-with-warehouse!
   warehouse
   (fn [database]
     (copy.tu/remap! database "ORDERS")
     (mt/with-dynamic-fn-redefs [table-rows-sample/table-rows-sample (fn [& _] (throw (ex-info "It failed" {})))]
       (let [{table-id :id} (copy.tu/sync-copy! database "ORDERS")]
         (testing "the copy is linked, with its columns and no fingerprint"
           (is (contains? (columns table-id) "SCORE"))
           (is (nil? (:fingerprint (get (fields table-id) "TOTAL"))))))))))

(deftest refingerprinting-a-copied-field-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [_database table-id]
     (let [coerce!  (fn [strategy]
                      (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [thunk] (thunk))]
                        (mt/user-http-request :crowberto :put 200 (str "field/" (:id (get (fields table-id) "TOTAL")))
                                              {:coercion_strategy strategy})))
           earliest #(get-in % ["TOTAL" :fingerprint :type :type/DateTime :earliest])]
       (testing "a new fingerprint for a Field whose type a user changed is of the copy, and the stored row of the
                 table keeps its own"
         ;; in workspace mode, in which a request of a user runs in the default worktree, which has the copy
         (mt/with-temp-env-var-value! [mb-workspaces-enabled "true"]
           (coerce! "Coercion/UNIXSeconds->DateTime")
           (is (= "1970-01-01T00:16:41Z" (earliest (fields table-id))))
           (is (= [1.0 100.0] (value-range (get (stored-fields table-id) "TOTAL"))))))))))

(deftest refingerprinting-a-column-that-only-the-copy-has-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [score (get (fields table-id) "SCORE")]
       (copy.tu/exec! (:details database) "UPDATE \"mb__isolation_ws\".PUBLIC__ORDERS SET SCORE = SCORE + 5000")
       (is (=? {:updated-fingerprints 1}
               (workspaces/call-refingerprinting-field score (fn [] (throw (ex-info "Not the copy" {}))))))
       (is (= [5010.0 6000.0] (value-range (get (fields table-id) "SCORE"))))
       (testing "the inactive stored Field of the table gets no fingerprint"
         (is (nil? (:fingerprint (get (stored-fields table-id) "SCORE")))))))))

(deftest refingerprinting-a-field-with-no-copy-test
  (testing "with no copy of the table, the fingerprint of the table goes to the stored row"
    (copy.tu/do-with-warehouse!
     warehouse
     (fn [database]
       (sync/sync-database! (:id database))
       (let [total (t2/select-one :model/Field
                                  :table_id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")
                                  :name "TOTAL")]
         (copy.tu/exec! (:details database) "UPDATE PUBLIC.ORDERS SET TOTAL = TOTAL + 500")
         (is (=? {:updated-fingerprints 1}
                 (workspaces/call-refingerprinting-field total #(sync/refingerprint-field! total))))
         (is (= [501.0 600.0] (value-range (t2/select-one :model/Field :id (:id total))))))))))

(deftest refingerprinting-the-field-of-a-stub-database-test
  (let [refingerprint (fn [database field]
                        (t2/update! :model/Database :id (:id database) {:is_stub true})
                        (workspaces/call-refingerprinting-field field #(sync/refingerprint-field! field)))]
    (testing "the refingerprint of a Field of a stub Database connects to no warehouse"
      (testing "control: a Field of a table with no copy"
        (copy.tu/do-with-warehouse!
         warehouse
         (fn [database]
           (sync/sync-database! (:id database))
           (is (= :sync/no-connection
                  (refingerprint database
                                 (t2/select-one :model/Field
                                                :table_id (t2/select-one-pk :model/Table
                                                                            :db_id (:id database) :name "ORDERS")
                                                :name "TOTAL")))))))
      (testing "a Field of a copied table"
        (copy.tu/do-with-copied-table!
         warehouse "ORDERS"
         (fn [database table-id]
           (is (= :sync/no-connection (refingerprint database (get (fields table-id) "SCORE"))))))))))

(defn- table-touches!
  "The ids of the Tables whose update event with no changed column `thunk` publishes."
  [thunk]
  (let [touched (atom #{})
        record  (fn [topic event]
                  (when (= :event/table-update topic)
                    (swap! touched into
                           (comp (filter #(= (into {} (:object %)) (into {} (:previous-object %))))
                                 (map (comp :id :object)))
                           (:changes event)))
                  event)]
    (with-redefs-fn {#'events.impl/publish-event! record, #'events/publish-event! record}
      thunk)
    @touched))

(deftest a-link-and-its-end-publish-the-update-of-the-table-test
  (copy.tu/do-with-warehouse!
   warehouse
   (fn [database]
     (sync/sync-database! (:id database))
     (copy.tu/remap! database "ORDERS")
     (let [table-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")]
       (testing "the first link"
         (is (= #{table-id} (table-touches! #(copy.tu/sync-copy! database "ORDERS")))))
       (testing "a link of a later run"
         (is (= #{table-id} (table-touches! #(copy.tu/sync-copy! database "ORDERS")))))
       (testing "a remapping that points at another copy is not linked any more"
         (is (= #{table-id}
                (table-touches! #(ws.table-remapping/add-mapping! (:id database)
                                                                  {:db "" :schema "PUBLIC" :table "ORDERS"}
                                                                  {:db "" :schema "mb__isolation_ws2" :table "PUBLIC__ORDERS"}))))
         (is (nil? (copy.tu/copy-table-id database "ORDERS"))))
       (testing "the delete of a linked remapping"
         (copy.tu/remap! database "ORDERS")
         (copy.tu/sync-copy! database "ORDERS")
         (let [copy-id (copy.tu/copy-table-id database "ORDERS")]
           (is (= #{table-id} (table-touches! #(ws.table-remapping/clear-mappings-for-db! (:id database)))))
           (testing "deletes the Table of the copy"
             (is (empty? (raw-tables [copy-id]))))))
       (testing "the delete of a remapping that is not linked publishes nothing"
         (copy.tu/remap! database "ORDERS")
         (is (= #{} (table-touches! #(ws.table-remapping/clear-mappings-for-db! (:id database))))))))))

(deftest deletes-take-statements-that-do-not-grow-with-the-linked-remappings-test
  (copy.tu/do-with-warehouse!
   ["CREATE SCHEMA \"mb__isolation_ws\""]
   (fn [database]
     (let [tables    (fn [schema prefix n]
                       (t2/insert-returning-pks! :model/Table (for [i (range n)]
                                                                {:db_id (:id database) :schema schema
                                                                 :name (str prefix i) :active true})))
           link-all! (fn [n]
                       (let [targets (tables "PUBLIC" (str (u/generate-nano-id) "_T") n)
                             copies  (tables "mb__isolation_ws" (str (u/generate-nano-id) "_C") n)]
                         (doseq [[target copy] (map vector targets copies)]
                           (t2/insert! :table_remapping {:database_id     (:id database)
                                                         :from_db         "", :from_schema "PUBLIC"
                                                         :from_table_name (str "T" target)
                                                         :to_db           "", :to_schema "mb__isolation_ws"
                                                         :to_table_name   (str "C" copy)
                                                         :from_table_id   target, :to_table_id copy
                                                         :created_at      [:now]}))))
           count-for (fn [n]
                       (apply min (repeatedly 2 #(do (link-all! n)
                                                     (t2/with-call-count [call-count]
                                                       (ws.table-remapping/clear-mappings-for-db! (:id database))
                                                       (call-count))))))]
       (count-for 1)
       (is (= (count-for 2) (count-for 6)))))))

;;; ------------------------------------------------ Remappings by worktree ------------------------------------------------

(def ^:private two-copies
  "A production table and two copies of it, each with another range. The schemas of the copies have names in upper
  case, without the prefix of the schemas of workspaces: the rewrite of native SQL writes a name unquoted, and H2 then
  reads it in upper case. So a sync lists these copies as tables of the warehouse, which no test of them reads."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT PRIMARY KEY, TOTAL INT)"
   "INSERT INTO PUBLIC.ORDERS SELECT X, X FROM SYSTEM_RANGE(1, 10)"
   "CREATE SCHEMA WS"
   "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, TOTAL INT)"
   "INSERT INTO WS.PUBLIC__ORDERS SELECT X, 1000 + X FROM SYSTEM_RANGE(1, 10)"
   "CREATE SCHEMA WS2"
   "CREATE TABLE WS2.PUBLIC__ORDERS (ID INT, TOTAL INT)"
   "INSERT INTO WS2.PUBLIC__ORDERS SELECT X, 2000 + X FROM SYSTEM_RANGE(1, 10)"])

(deftest each-worktree-queries-the-copies-it-follows-test
  (copy.tu/do-with-warehouse!
   two-copies
   (fn [database]
     (sync/sync-database! (:id database))
     (ws.table-remapping/add-mapping! (:id database)
                                      {:db "" :schema "PUBLIC" :table "ORDERS"}
                                      {:db "" :schema "WS" :table "PUBLIC__ORDERS"})
     (mt/with-temp [:model/RemoteSyncWorktree {w :id} {:branch "copies"}]
       (let [table-id (:id (copy.tu/sync-copy! database "ORDERS"))
             mp       #(lib-be/application-database-metadata-provider (:id database))
             native   #(lib/native-query (mp) "SELECT MIN(TOTAL) FROM PUBLIC.ORDERS")
             mbql     #(lib/aggregate (lib/query (mp) (lib.metadata/table (mp) table-id))
                                      (lib/min (lib.metadata/field (mp) (:id (get (fields table-id) "TOTAL")))))
             least    (fn [query] (ffirst (mt/rows (qp/process-query (query)))))
             key      #(vec (#'qp.cache/cache-key (native)))
             default  (fn [f] (mdb/with-default-worktree-scope (f)))
             in-w     (fn [f] (mdb/with-worktree-scope w (f)))]
         (testing "premise: the default worktree follows its own remapping"
           (is (= [1001 1001] [(default #(least native)) (default #(least mbql))])))
         (testing "a worktree with no remapping of its own queries the real table"
           (is (= [1 1] [(in-w #(least native)) (in-w #(least mbql))]))
           (testing "and finds no cached result of the default worktree"
             (is (not= (default key) (in-w key)))))
         (in-w (fn []
                 (ws.table-remapping/add-mapping! (:id database)
                                                  {:db "" :schema "PUBLIC" :table "ORDERS"}
                                                  {:db "" :schema "WS2" :table "PUBLIC__ORDERS"})
                 (copy.tu/sync-copy! database "ORDERS")))
         (testing "a worktree with a remapping of its own follows its own"
           (is (= [2001 2001] [(in-w #(least native)) (in-w #(least mbql))])))
         (testing "and the default worktree still follows its own"
           (is (= [1001 1001] [(default #(least native)) (default #(least mbql))])))
         (testing "a cached result of one is not found by the other"
           (is (not= (default key) (in-w key)))))))))

(deftest a-remapping-that-is-not-linked-yet-has-its-own-cached-results-test
  (copy.tu/do-with-warehouse!
   two-copies
   (fn [database]
     (mt/with-temp [:model/RemoteSyncWorktree {w :id} {:branch "not-linked"}]
       (let [native  #(lib/native-query (lib-be/application-database-metadata-provider (:id database))
                                        "SELECT MIN(TOTAL) FROM PUBLIC.ORDERS")
             least   #(ffirst (mt/rows (qp/process-query (native))))
             key     #(vec (#'qp.cache/cache-key (native)))
             default (fn [f] (mdb/with-default-worktree-scope (f)))
             in-w    (fn [f] (mdb/with-worktree-scope w (f)))]
         ;; what a run does before it writes its copy: the remapping is in place, and no copy is synced or linked
         (in-w #(ws.table-remapping/add-mapping! (:id database)
                                                 {:db "" :schema "PUBLIC" :table "ORDERS"}
                                                 {:db "" :schema "WS2" :table "PUBLIC__ORDERS"}))
         (testing "premise: the worktree's query reads its copy, and the default worktree's reads the table"
           (is (= [2001 1] [(in-w least) (default least)])))
         (testing "a cached result of one is not found by the other"
           (is (not= (default key) (in-w key)))))))))
