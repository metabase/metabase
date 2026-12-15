(ns ^:mb/driver-tests metabase.sync.sync-metadata.fields-drivers-test
  "The tests from [[metabase.sync.sync-metadata.fields-test]] that exercise database drivers."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.util :as driver.u]
   [metabase.events.test-util :as events.tu]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.sync.core :as sync]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.fields :as sync-fields]
   [metabase.sync.sync-metadata.fields-test :as fields-test]
   [metabase.sync.sync-metadata.fields.sync-instances :as sync-instances]
   [metabase.sync.sync-metadata.fks :as sync-fks]
   [metabase.sync.sync-metadata.tables :as sync-tables]
   [metabase.sync.updates :as sync.updates]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.util :as u]
   [toucan2.connection :as t2.connection]
   [toucan2.core :as t2]))

(deftest ^:synchronized sync-fks-and-fields-test
  (testing (str "[[sync-fields/sync-fields-for-table!]] and [[sync-fks/sync-fks-for-table!]] should sync fields and fks"
                "in the same way that [[sync-fields/sync-fields!]] and [[sync-fks/sync-fks!]] do")
    (mt/test-drivers (mt/normal-drivers-with-feature :metadata/key-constraints)
      (mt/dataset fields-test/country
        (let [tables (t2/select :model/Table :db_id (mt/id))]
          (doseq [[message sync-fields-and-fks!] {"for specific tables" (fn []
                                                                          (run! sync-fields/sync-fields-for-table! tables)
                                                                          (run! sync-fks/sync-fks-for-table! tables))
                                                  "for entire DB"       (fn []
                                                                          (sync-fields/sync-fields! (lib.metadata/database (mt/metadata-provider)))
                                                                          (sync-fks/sync-fks! (lib.metadata/database (mt/metadata-provider))))}]
            (testing message
              ;; do this in a transaction so deleting all the Fields isn't permanent
              (t2/with-transaction [_ t2.connection/*current-connectable* {:rollback-only true}]
                ;; 1. delete the fields that were just synced
                (t2/delete! :model/Field :table_id [:in (map :id tables)])
                ;; 2. reset the sync status for each table
                (t2/update! :model/Table :id [:in (map :id tables)] {:initial_sync_status "incomplete"})
                ;; 3. sync the metadata for each table
                (if (= "for entire DB" message)
                  (let [tables-updated (atom nil)
                        original-set-initial-table-sync-complete-for-db! (mt/original-fn #'sync.updates/set-initial-table-sync-complete-for-db!)]
                    (mt/with-dynamic-fn-redefs [sync.updates/set-initial-table-sync-complete-for-db!
                                                (fn [& args]
                                                  (let [r (apply original-set-initial-table-sync-complete-for-db! args)]
                                                    (reset! tables-updated r)
                                                    r))]
                      (sync-fields-and-fks!)
                      (testing "Correct number fo tables updated by set-initial-table-sync-complete-for-db! in batches"
                        (is (= 2 @tables-updated)))))
                  (sync-fields-and-fks!))
                (let [continent-id-field (t2/select-one :model/Field :table_id (mt/id :continent) {:where [:= [:lower :name] "id"]})]
                  (is (= [{:name "continent_id", :semantic_type :type/FK, :fk_target_field_id (u/the-id continent-id-field)}
                          {:name "id",           :semantic_type :type/PK, :fk_target_field_id nil}
                          {:name "name",         :semantic_type nil,      :fk_target_field_id nil}]
                         (->> (t2/select [:model/Field
                                          [[:lower :name] :name]
                                          :semantic_type
                                          :fk_target_field_id]
                                         :table_id [:in (map :id tables)])
                              distinct
                              (sort-by :name)))))))))))))

(deftest sync-fields-resilient-to-non-existence-test
  (testing "[[sync-fields/sync-fields-for-table!]] doesn't crash on a non-existent table (SEM-39)"
    (mt/test-drivers (mt/normal-drivers)
      (let [table (t2/instance :model/Table {:id 321 :db_id (mt/id) :name "tbl"})]
        (is (not= ::thrown
                  (try (sync-fields/sync-fields-for-table! (lib.metadata/database (mt/metadata-provider)) table)
                       (catch Throwable _ ::thrown))))))))

(deftest visibility-type-stays-normal-after-manual-change-test
  (testing "visibility_type remains :normal after being manually changed from :details-only"
    (mt/test-driver :postgres
      (tx/drop-if-exists-and-create-db! driver/*driver* "visibility_type_json_test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name  "visibility_type_json_test"
                                                                 :json-unfolding true})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (doseq [statement
                ["CREATE TABLE IF NOT EXISTS test_table (
                    id INT PRIMARY KEY,
                    something JSONB);"
                 "INSERT INTO test_table (id, something) VALUES (
                    1,
                    jsonb_build_object(
                     'field1', repeat('Lorem ipsum dolor sit amet, consectetur adipiscing elit. Sed do eiusmod tempor incididunt ut labore et dolore magna aliqua. ', 500),
                     'field2', repeat('The quick brown fox jumps over the lazy dog. Pack my box with five dozen liquor jugs. How vexingly quick daft zebras jump! ', 500)));"]]
          (jdbc/execute! spec [statement]))
        (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
          (mt/with-db database
            (sync/sync-database! (:id database))
            (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id database) :name "test_table")
                  field-after-first-sync (t2/select-one :model/Field :table_id table-id :name "something")]
              (is (= :details-only (:visibility_type field-after-first-sync))
                  "First sync should set visibility_type to :details-only for large JSONB"))
            (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id database) :name "test_table")
                  field-id (t2/select-one-pk :model/Field :table_id table-id :name "something")]
              (mt/user-http-request :crowberto :put 200 (format "field/%d" field-id) {:visibility_type :normal})
              (is (= :normal (:visibility_type (t2/select-one :model/Field :id field-id)))
                  "Manual change should set visibility_type to :normal"))
            (sync/sync-database! (:id database))
            (let [table-id (t2/select-one-pk :model/Table :db_id (u/the-id database) :name "test_table")
                  field-id (t2/select-one-pk :model/Field :table_id table-id :name "something")]
              (is (= :normal (:visibility_type (t2/select-one :model/Field :id field-id)))
                  "Second sync should preserve manually set :normal visibility_type"))))))))

(deftest hiding-a-case-variant-table-leaves-the-other-tables-fields-alone-test
  (testing "hiding one of two tables whose names differ only in case does not move its columns onto the other"
    (mt/test-driver :postgres
      (tx/drop-if-exists-and-create-db! driver/*driver* "hidden_case_variant_table_test")
      (let [details (mt/dbdef->connection-details :postgres :db {:database-name "hidden_case_variant_table_test"})
            spec    (sql-jdbc.conn/connection-details->spec :postgres details)]
        (doseq [statement ["CREATE TABLE \"Foo\" (a INT, b INT);"
                           "CREATE TABLE \"foo\" (x INT, y INT);"]]
          (jdbc/execute! spec [statement]))
        (doseq [[hidden visible expected] [["foo" "Foo" {"a" true, "b" true}]
                                           ["Foo" "foo" {"x" true, "y" true}]]]
          (testing (format "hiding %s" hidden)
            (mt/with-temp [:model/Database database {:engine :postgres, :details details}]
              (sync-metadata/sync-db-metadata! (:id database))
              (let [table-id       #(t2/select-one-pk :model/Table :db_id (u/the-id database) :name %)
                    active-by-name #(t2/select-fn->fn :name :active :model/Field :table_id (table-id %))]
                (is (= expected (active-by-name visible)))
                (mt/user-http-request :crowberto :put 200 (format "table/%d" (table-id hidden)) {:data_layer "hidden"})
                (sync-metadata/sync-db-metadata! (:id database))
                (is (= expected (active-by-name visible)))))))))))

(deftest sync-keeps-custom-field-order-test
  (testing "sync keeps positions of table whose field order users set to custom (#86100)"
    (mt/test-driver :h2
      (mt/with-temp-copy-of-db
        (let [table-id     (mt/id :venues)
              custom-order (vec (reverse (t2/select-pks-vec :model/Field :table_id table-id {:order-by [:database_position]})))
              field-order  #(t2/select-pks-vec :model/Field :table_id table-id {:order-by [:position]})]
          (mt/user-http-request :crowberto :put 200 (format "table/%d/fields/order" table-id) custom-order)
          (dotimes [_ 2]
            (is (= custom-order (field-order)))
            (sync-fields/sync-fields-for-table! (t2/select-one :model/Table :id table-id))))))))

(defn- h2-warehouse-spec
  "The JDBC spec of the in-memory H2 warehouse named `warehouse-name`."
  [warehouse-name]
  {:classname "org.h2.Driver" :subprotocol "h2" :subname (str "mem:" warehouse-name ";DB_CLOSE_DELAY=-1")})

(defn- do-with-h2-warehouse!
  "Call `(f database-id spec)` with a Database, inserted and cleaned up by hand since the transaction of `with-temp`
  would change what sync caches, over a fresh in-memory H2 warehouse with the JDBC `spec` and `n` Tables `T0`, `T1` and
  so on of the columns `ID`, `A`, `B` and `C`."
  [warehouse-name n f]
  (let [spec (h2-warehouse-spec warehouse-name)]
    (jdbc/execute! spec ["DROP ALL OBJECTS"])
    (doseq [i (range n)]
      (jdbc/execute! spec [(format "CREATE TABLE T%d (ID INT PRIMARY KEY, A VARCHAR, B VARCHAR, C VARCHAR)" i)]))
    (mt/with-model-cleanup [:model/Database]
      (f (t2/insert-returning-pk! :model/Database {:name    warehouse-name
                                                   :engine  :h2
                                                   :details {:db (str "mem:" warehouse-name ";DB_CLOSE_DELAY=-1")}})
         spec))))

(defn- sync-step-statement-counts!
  "The number of app DB statements each of `steps`, pairs of a key and a function of the Database, issues in order over
  a warehouse of `n` Tables after `(prepare! database-id spec)`, with what `(check database-id)` returns afterwards
  under `:check`."
  [n prepare! steps check]
  (do-with-h2-warehouse!
   (str "sync_statement_counts_" n) n
   (fn [db-id spec]
     (prepare! db-id spec)
     (let [database (driver.u/lib-database db-id)]
       (-> (into {}
                 (map (fn [[k step!]]
                        [k (events.tu/real-statement-count! #(step! database))]))
                 steps)
           (assoc :check (check db-id)))))))

(defn- statement-counts-at-two-sizes!
  "[[sync-step-statement-counts!]] at 4 and 16 Tables, the lower of two measurements at each size so that a one-time
  read such as a cache refill does not count, after a warm-up at 2 Tables."
  ([prepare! steps]
   (statement-counts-at-two-sizes! prepare! steps (constantly nil)))
  ([prepare! steps check]
   (sync-step-statement-counts! 2 prepare! steps check)
   (mapv (fn [n]
           (merge-with #(if (number? %1) (min %1 %2) %1)
                       (sync-step-statement-counts! n prepare! steps check)
                       (sync-step-statement-counts! n prepare! steps check)))
         [4 16])))

(defn- sync-tables!
  "Sync the Tables of the Database with `db-id`, but not their Fields."
  [db-id _spec]
  (sync-tables/sync-tables-and-database! (driver.u/lib-database db-id)))

(defn- sync-metadata!
  "Sync the metadata of the Database with `db-id`."
  [db-id _spec]
  (sync-metadata/sync-db-metadata! db-id))

(deftest sync-fields-statement-count-test
  (mt/test-driver :h2
    (testing "sync-fields! issues as many statements for 16 Tables as for 4"
      (testing "when every Table is new"
        (let [[small large] (statement-counts-at-two-sizes! sync-tables! [[:fields sync-fields/sync-fields!]])]
          (is (= small large))))
      (testing "when nothing changed"
        (let [[small large] (statement-counts-at-two-sizes! sync-metadata! [[:fields sync-fields/sync-fields!]])]
          (is (= small large))))
      (testing "when a column is dropped from every Table"
        (let [[small large] (statement-counts-at-two-sizes!
                             (fn [db-id spec]
                               (sync-metadata! db-id spec)
                               (doseq [table-name (t2/select-fn-vec :name :model/Table :db_id db-id)]
                                 (jdbc/execute! spec [(format "ALTER TABLE %s DROP COLUMN C" table-name)])))
                             [[:fields sync-fields/sync-fields!]]
                             (fn [db-id]
                               (t2/count :model/Field
                                         :table_id [:in (t2/select-pks-vec :model/Table :db_id db-id)]
                                         :name "C"
                                         :active false)))]
          (is (= (:fields small) (:fields large)))
          (testing "and retires that column in every Table"
            (is (= [4 16] [(:check small) (:check large)]))))))))

(deftest sync-fields-retire-failure-logs-once-test
  (mt/test-driver :h2
    (testing "when retiring dropped columns fails, one error is logged for the Table, not one per Field"
      (do-with-h2-warehouse!
       "sync_fields_retire_failure" 1
       (fn [db-id spec]
         (sync-tables! db-id spec)
         (sync-fields/sync-fields! (driver.u/lib-database db-id))
         (doseq [column ["A" "B" "C"]]
           (jdbc/execute! spec [(format "ALTER TABLE T0 DROP COLUMN %s" column)]))
         (let [update-fields! (mt/original-fn #'sync.updates/update-fields!)]
           (mt/with-dynamic-fn-redefs [sync.updates/update-fields! (fn [rows & more]
                                                                     (if (some #(false? (:active %)) rows)
                                                                       (throw (java.sql.SQLException. "connection is closed"))
                                                                       (apply update-fields! rows more)))]
             (mt/with-log-messages-for-level [messages [metabase.sync.util :warn]]
               (sync-fields/sync-fields! (driver.u/lib-database db-id))
               (is (= 1 (count (filter #(re-find #"Error retiring" (:message %)) (messages)))))
               (is (some #(re-find #"Error retiring 3 Fields" (:message %)) (messages)))))))))))

(deftest sync-reactivated-tables-statement-count-test
  (mt/test-driver :h2
    (testing "syncing Tables that come back issues as many statements for 16 Tables as for 4"
      (let [[small large] (statement-counts-at-two-sizes!
                           (fn [db-id spec]
                             (sync-metadata! db-id spec)
                             (t2/update! :model/Table :db_id db-id {:active false}))
                           [[:tables sync-tables/sync-tables-and-database!]
                            [:fields sync-fields/sync-fields!]]
                           (fn [db-id] (t2/count :model/Table :db_id db-id :active true)))]
        (is (= (:tables small) (:tables large)))
        (is (= (:fields small) (:fields large)))
        (testing "and reactivates every Table"
          (is (= [4 16] [(:check small) (:check large)])))))))

(deftest sync-fields-isolates-failing-table-test
  (mt/test-driver :h2
    (testing "a Table whose columns cannot be read fails alone and the other Tables of its chunk are synced"
      (do-with-h2-warehouse!
       "sync_fields_failing_table" 4
       (fn [db-id spec]
         (sync-tables! db-id spec)
         (let [original (mt/original-fn #'fetch-metadata/include-nested-fields-for-table)
               field-count #(t2/count :model/Field :table_id (t2/select-one-pk :model/Table :db_id db-id :name %))]
           (mt/with-dynamic-fn-redefs [fetch-metadata/include-nested-fields-for-table
                                       (fn [fields database table remap-table]
                                         (if (= "T1" (:name table))
                                           (throw (ex-info "boom" {}))
                                           (original fields database table remap-table)))]
             (mt/with-log-messages-for-level [messages [metabase.sync.sync-metadata.fields :warn]]
               (is (= {:total-fields 16 :updated-fields 12}
                      (sync-fields/sync-fields! (driver.u/lib-database db-id))))
               (is (some #(re-find #"T1" (:message %)) (messages)))))
           (is (= {"T0" 4 "T1" 0 "T2" 4 "T3" 4}
                  (into {} (map (juxt identity field-count)) ["T0" "T1" "T2" "T3"])))))))))

(deftest sync-fields-falls-back-to-table-by-table-test
  (mt/test-driver :h2
    (testing "when syncing the Tables of a chunk together fails, each of them is synced on its own"
      (do-with-h2-warehouse!
       "sync_fields_fallback" 4
       (fn [db-id spec]
         (sync-tables! db-id spec)
         (mt/with-dynamic-fn-redefs [sync-instances/sync-instances-of-tables! (fn [_entries] (throw (ex-info "boom" {})))]
           (is (= {:total-fields 16 :updated-fields 16}
                  (sync-fields/sync-fields! (driver.u/lib-database db-id)))))
         (is (= 16 (t2/count :model/Field
                             :table_id [:in (t2/select-pks-vec :model/Table :db_id db-id)]
                             :active true))))))))
