(ns ^:mb/driver-tests metabase-enterprise.workspaces.table-copy-test
  "What a worktree reads after a run, and what the main app does, with the copies written straight into the warehouse."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase-enterprise.workspaces.table-copy :as table-copy]
   [metabase-enterprise.workspaces.table-remapping :as ws.table-remapping]
   [metabase.app-db.core :as mdb]
   [metabase.driver.util :as driver.u]
   [metabase.parameters.field-values :as params.field-values]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [metabase.test.fixtures :as fixtures]
   [metabase.warehouse-schema.models.field-values :as field-values]
   [toucan2.core :as t2]))

(use-fixtures :once (fixtures/initialize :db))

(def ^:private target {:schema "PUBLIC" :name "ORDERS"})

(def ^:private copy {:schema "mb__isolation_x" :name "PUBLIC__ORDERS"})

(defn- exec! [& statements]
  (doseq [statement statements]
    (jdbc/execute! one-off-dbs/*conn* [statement])))

(defn- write-copy!
  "Replace the copy with a table of `columns`, as a run does."
  [columns]
  (exec! "DROP TABLE IF EXISTS \"mb__isolation_x\".\"PUBLIC__ORDERS\""
         (format "CREATE TABLE \"mb__isolation_x\".\"PUBLIC__ORDERS\" (%s)" columns)))

(defn- do-with-worktree!
  "Call `f` with the id of a worktree, in a blank Database with an isolation schema."
  [f]
  (mt/test-driver :h2
    (one-off-dbs/with-blank-db
      (exec! "CREATE SCHEMA \"mb__isolation_x\"")
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id} {:branch "copy-branch"}]
        (f worktree-id)))))

(defn- record!
  "Record that `target` is remapped to `place` in the worktree with `worktree-id`, as a run does before it syncs."
  ([worktree-id]
   (record! worktree-id copy))
  ([worktree-id {:keys [schema], table-name :name}]
   (mdb/with-worktree-scope worktree-id
     (ws.table-remapping/add-mapping! (mt/id) {:schema (:schema target) :table (:name target)}
                                      {:schema schema :table table-name}))))

(defn- sync-copy!
  "What a run does after it wrote its copy."
  [worktree-id]
  (record! worktree-id)
  (mdb/with-worktree-scope worktree-id
    (table-copy/sync-copy! (driver.u/lib-database (mt/id)) target copy)))

(defn- shown
  "The tables that the worktree with `worktree-id` lists: name to the base types of the columns by name."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (t2/select-fn->fn :name
                      #(t2/select-fn->fn :name :base_type :model/Field :table_id (:id %) :active true)
                      :model/Table :db_id (mt/id) :active true)))

(defn- link
  "The Table ids of the remapping of the worktree with `worktree-id`."
  [worktree-id]
  (mdb/with-worktree-scope worktree-id
    (t2/select-one [:model/TableRemapping :from_table_id :to_table_id] :database_id (mt/id))))

(deftest new-table-test
  (testing "a table that only the worktree has: listed there with the columns of the copy, and not in the main app"
    (do-with-worktree!
     (fn [worktree-id]
       (write-copy! "ID INT, TOTAL DOUBLE PRECISION")
       (let [table (sync-copy! worktree-id)]
         (is (= {"ORDERS" {"ID" :type/Integer "TOTAL" :type/Float}} (shown worktree-id)))
         (is (= {} (shown mdb/default-worktree-id)))
         (testing "the main row is an inactive output of a transform"
           (is (=? {:active false :schema "PUBLIC" :name "ORDERS" :data_source :metabase-transform
                    :data_authority :computed}
                   (t2/select-one :model/Table :id (:id table)))))
         (testing "when the main app gets the table, it takes the ids that the worktree used"
           (let [field-ids #(t2/select-fn->pk :name :model/Field :table_id (:id table))
                 before    (field-ids)]
             (exec! "CREATE TABLE \"PUBLIC\".\"ORDERS\" (ID INT, TOTAL DOUBLE PRECISION)")
             (sync/sync-database! (mt/id) {:scan :schema})
             (is (= (:id table) (t2/select-one-pk :model/Table :db_id (mt/id) :name "ORDERS" :active true)))
             (is (= before (field-ids)))
             (is (= {"ORDERS" {"ID" :type/Integer "TOTAL" :type/Float}} (shown mdb/default-worktree-id))))))))))

(deftest changed-columns-test
  (do-with-worktree!
   (fn [worktree-id]
     (exec! "CREATE TABLE \"PUBLIC\".\"ORDERS\" (ID INT, TOTAL INT, NOTE VARCHAR)")
     (sync/sync-database! (mt/id) {:scan :schema})
     (let [main-table (t2/select-one-pk :model/Table :db_id (mt/id) :name "ORDERS")
           main-ids   (t2/select-fn->pk :name :model/Field :table_id main-table)
           main-shown {"ORDERS" {"ID" :type/Integer "TOTAL" :type/Integer "NOTE" :type/Text}}]
       (is (= main-shown (shown worktree-id)) "premise: before a run the worktree reads the main table")
       (testing "a column added, one dropped, one with another type"
         (write-copy! "ID INT, TOTAL DOUBLE PRECISION, TAX INT")
         (is (= main-table (:id (sync-copy! worktree-id))))
         (is (= {"ORDERS" {"ID" :type/Integer "TOTAL" :type/Float "TAX" :type/Integer}} (shown worktree-id)))
         (testing "the ids of the others stay"
           (is (= (select-keys main-ids ["ID" "TOTAL"])
                  (mdb/with-worktree-scope worktree-id
                    (t2/select-fn->pk :name :model/Field :table_id main-table :name [:in ["ID" "TOTAL"]]))))))
       (testing "a second run changes the columns again"
         (write-copy! "ID INT, NOTE INT, \"Total\" INT")
         (sync-copy! worktree-id)
         (is (= {"ORDERS" {"ID" :type/Integer "NOTE" :type/Integer "Total" :type/Integer}} (shown worktree-id))))
       (testing "a full sync keeps the copy linked"
         (let [before (link worktree-id)]
           (is (every? some? (vals before)))
           (sync/sync-database! (mt/id) {:scan :schema})
           (is (= before (link worktree-id)))
           (is (true? (mdb/with-warehouse-tables
                        (t2/select-one-fn :active :model/Table :id (:to_table_id before)))))
           (is (= {"ORDERS" {"ID" :type/Integer "NOTE" :type/Integer "Total" :type/Integer}} (shown worktree-id)))))
       (testing "the main app reads its own table throughout"
         (is (= main-shown (shown mdb/default-worktree-id))))))))

(deftest copy-that-cannot-be-synced-test
  (do-with-worktree!
   (fn [worktree-id]
     (exec! "CREATE TABLE \"PUBLIC\".\"ORDERS\" (ID INT)")
     (sync/sync-database! (mt/id) {:scan :schema})
     (testing "sync finds no copy: nothing is thrown, the copy is not linked, and the worktree reads the main table"
       (mt/with-log-messages-for-level [messages [metabase-enterprise.workspaces.table-copy :warn]]
         (is (some? (sync-copy! worktree-id)))
         (is (= [:warn] (map :level (messages)))))
       (is (=? {:to_table_id nil} (link worktree-id)))
       (is (= {"ORDERS" {"ID" :type/Integer}} (shown worktree-id))))
     (testing "sync fails: the same"
       (write-copy! "ID INT, TAX INT")
       (mt/with-dynamic-fn-redefs [sync/sync-table! (fn [_table] (throw (ex-info "no" {})))]
         (mt/with-log-messages-for-level [messages [metabase-enterprise.workspaces.table-copy :warn]]
           (is (nil? (sync-copy! worktree-id)))
           (is (= [:warn] (map :level (messages))))))
       (is (=? {:to_table_id nil} (link worktree-id)))
       (is (= {"ORDERS" {"ID" :type/Integer}} (shown worktree-id)))))))

(deftest remapping-that-changed-during-the-sync-test
  (do-with-worktree!
   (fn [worktree-id]
     (write-copy! "ID INT")
     (sync-copy! worktree-id)
     (is (some? (:to_table_id (link worktree-id))) "premise")
     (testing "a remapping that is pointed at another copy is no longer linked to the earlier one"
       (record! worktree-id {:schema "mb__isolation_y" :name "PUBLIC__ORDERS"})
       (is (nil? (:to_table_id (link worktree-id)))))
     (testing "and the sync of the earlier copy does not link it"
       (mdb/with-worktree-scope worktree-id
         (table-copy/sync-copy! (driver.u/lib-database (mt/id)) target copy))
       (is (nil? (:to_table_id (link worktree-id))))))))

(deftest field-values-test
  (do-with-worktree!
   (fn [worktree-id]
     (exec! "CREATE TABLE \"PUBLIC\".\"ORDERS\" (STATUS VARCHAR)"
            "INSERT INTO \"PUBLIC\".\"ORDERS\" VALUES ('main')")
     (sync/sync-database! (mt/id))
     (let [field  (t2/select-one :model/Field :name "STATUS" :table_id [:in (t2/select-pks-set :model/Table :db_id (mt/id))])
           values (fn [worktree-id]
                    (mdb/with-worktree-scope worktree-id
                      (mt/with-current-user (mt/user->id :crowberto)
                        (:values (field-values/get-or-create-full-field-values!
                                  (t2/select-one :model/Field :id (:id field)))))))
           write! (fn [value]
                    (write-copy! "STATUS VARCHAR")
                    (exec! (format "INSERT INTO \"mb__isolation_x\".\"PUBLIC__ORDERS\" VALUES ('%s')" value))
                    (sync-copy! worktree-id))]
       (is (= ["main"] (values mdb/default-worktree-id)) "premise")
       (testing "a worktree reads the values that its last run wrote"
         (write! "first")
         (is (= ["first"] (values worktree-id)))
         (write! "second")
         (is (= ["second"] (values worktree-id))))
       (testing "and the main app its own"
         (is (= ["main"] (values mdb/default-worktree-id))))))))

(deftest field-values-of-a-copy-that-is-not-shown-test
  (testing "values that a worktree stores for a Field of the main app are the main app's"
    (do-with-worktree!
     (fn [worktree-id]
       (exec! "CREATE TABLE \"PUBLIC\".\"ORDERS\" (ID INT, STATUS VARCHAR)"
              "INSERT INTO \"PUBLIC\".\"ORDERS\" VALUES (1, 'main')")
       (sync/sync-database! (mt/id) {:scan :schema})
       (let [table-id (t2/select-one-pk :model/Table :db_id (mt/id) :name "ORDERS")
             fields   (t2/select-fn->fn :name :id :model/Field :table_id table-id)
             read!    (fn [worktree-id constraints]
                        (mdb/with-worktree-scope worktree-id
                          (mt/with-current-user (mt/user->id :crowberto)
                            (:values (params.field-values/get-or-create-field-values!
                                      (t2/select-one :model/Field :id (fields "STATUS"))
                                      constraints)))))]
         (t2/update! :model/Field :id (fields "STATUS") {:has_field_values :list})
         (write-copy! "ID INT, STATUS VARCHAR")
         (exec! "INSERT INTO \"mb__isolation_x\".\"PUBLIC__ORDERS\" VALUES (1, 'copy')")
         (mt/with-dynamic-fn-redefs [sync/sync-table! (fn [_table] (throw (ex-info "no" {})))]
           (sync-copy! worktree-id))
         (is (nil? (:to_table_id (link worktree-id))) "premise: the copy is not linked")
         (doseq [[kind constraints] {"all values"      nil
                                     "filtered values" [{:field-id (fields "ID") :op := :value 1}]}]
           (testing kind
             (is (= ["main"] (read! worktree-id constraints)))
             (is (= ["main"] (read! mdb/default-worktree-id constraints))))))))))
