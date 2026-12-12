(ns metabase-enterprise.workspaces.table-copy-test
  "What a run records of the copy of a table that it wrote into a workspace, and what analysis of that copy finds: the
  default worktree reads them, and the stored Table and Field rows, which sync keeps, do not change."
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.table-copy-test-util :as copy.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.core :as sync]
   [metabase.sync.db :as sync.db]
   [metabase.sync.sync-metadata.tables :as sync-metadata.tables]
   [metabase.sync.updates :as sync.updates]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.workspaces.core :as workspaces]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(use-fixtures :each
  (fn [thunk]
    (mt/with-premium-features #{:workspaces}
      (thunk))))

(def ^:private warehouse
  "A production table, and a copy of it with another range, no keys, a retyped column, and columns of its own."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, TOTAL INT DEFAULT 7 NOT NULL,
                                CREATED_AT TIMESTAMP, EMAIL VARCHAR(40))"
   "INSERT INTO PUBLIC.ORDERS (TOTAL, CREATED_AT, EMAIL)
    SELECT X, TIMESTAMP '2024-01-01 00:00:00', 'user' || X || '@example.com' FROM SYSTEM_RANGE(1, 100)"
   "CREATE SCHEMA WS"
   "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, TOTAL INT, CREATED_AT VARCHAR(20), EMAIL VARCHAR(40), SCORE INT,
                                    SEGMENT VARCHAR(10), NOTE VARCHAR(100), LATITUDE DOUBLE PRECISION)"
   "INSERT INTO WS.PUBLIC__ORDERS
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

(defn- value-range [field]
  ((juxt :min :max) (get-in field [:fingerprint :type :type/Number])))

;;; ------------------------------------------------- What is recorded -------------------------------------------------

(deftest a-table-that-only-the-copy-has-test
  (testing "a table that production lacks is listed with the copy's columns, and its stored rows are inactive"
    (copy.tu/do-with-warehouse!
     ["CREATE SCHEMA WS"
      "CREATE TABLE WS.PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10))"]
     (fn [database]
       (copy.tu/remap! database "NEW_ONE")
       (let [{table-id :id} (copy.tu/record-copy! database "NEW_ONE")]
         (is (=? {:schema "PUBLIC", :name "NEW_ONE", :active true} (t2/select-one :model/Table :id table-id)))
         (is (= {"ID" :type/Integer "EXTRA" :type/Text} (columns table-id)))
         (mdb/with-stored-rows-scope
           (is (false? (t2/select-one-fn :active :model/Table :id table-id)))
           (is (= {} (columns table-id)))))))))

(deftest stored-rows-do-not-change-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [stored #(mdb/with-stored-rows-scope
                     [(t2/select :model/Table :db_id (:id database) {:order-by [[:id :asc]]})
                      (t2/select :model/Field :table_id table-id {:order-by [[:id :asc]]})])
           before (stored)]
       (copy.tu/record-copy! database "ORDERS")
       (is (= before (stored)))
       (testing "premise: the copy has columns and values of its own"
         (is (contains? (columns table-id) "SCORE"))
         (is (= [1001.0 1100.0] (value-range (get (fields table-id) "TOTAL")))))))))

(deftest copy-columns-match-fields-as-sync-does-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, \"Total\" INT)"
    "CREATE TABLE PUBLIC.TWINS (ID INT, \"id\" INT)"
    "CREATE SCHEMA WS"
    "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, \"total\" INT)"
    "CREATE TABLE WS.PUBLIC__TWINS (ID INT, \"id\" INT)"]
   "ORDERS"
   (fn [database table-id]
     (testing "a column whose name differs from the Field's only in case is that Field, with the copy's name"
       (is (= {"ID" :type/Integer "total" :type/Integer} (columns table-id)))
       (is (= (:id (get (stored-fields table-id) "Total")) (:id (get (fields table-id) "total")))))
     (testing "two columns that differ only in case are two Fields, as sync makes them"
       (copy.tu/remap! database "TWINS")
       (let [{twins-id :id} (copy.tu/record-copy! database "TWINS")]
         (is (= {"ID" :type/Integer "id" :type/Integer} (columns twins-id)))
         (is (= 2 (count (stored-fields twins-id)))))))))

(deftest a-run-with-no-remapping-records-no-copy-test
  (copy.tu/do-with-warehouse!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, TOTAL INT)"
    "CREATE SCHEMA WS"
    "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, EXTRA VARCHAR(10))"]
   (fn [database]
     (sync/sync-database! (:id database))
     (testing "with no remapping, as when a schema change deleted it during the run, readers read production"
       (is (nil? (copy.tu/record-copy! database "ORDERS")))
       (is (nil? (copy.tu/record-copy! database "NEW_ONE")))
       (is (zero? (t2/count :model/TableWorkspaceCopy)))
       (is (not (t2/exists? :model/Table :db_id (:id database) :name "NEW_ONE")))))))

(deftest concurrent-inserts-of-the-stored-rows-test
  (copy.tu/do-with-warehouse!
   ["CREATE SCHEMA WS"
    "CREATE TABLE WS.PUBLIC__NEW_ONE (ID INT, EXTRA VARCHAR(10), MORE INT)"]
   (fn [database]
     (copy.tu/remap! database "NEW_ONE")
     (let [raced          (atom #{})
           once!          (fn [what f] (when-not (contains? (first (swap-vals! raced conj what)) what) (f)))
           create-fields! (mt/original-fn #'sync.updates/create-fields!)
           find-table     (mt/original-fn #'sync.db/table-by-schema-and-name)
           delete-copies! (mt/original-fn #'warehouse-schema.db/delete-table-workspace-copies-of-tables!)]
       (mt/with-dynamic-fn-redefs
         [sync.db/table-by-schema-and-name
          (fn [& args]
            (u/prog1 (apply find-table args)
              (once! :table (fn [] (sync-metadata.tables/create-table!
                                    (lib.metadata/database
                                     (lib-be/application-database-metadata-provider (:id database)))
                                    {:schema "PUBLIC" :name "NEW_ONE"})))))
          ;; another writer inserts the row of EXTRA only
          sync.updates/create-fields!
          (fn [rows]
            (once! :field (fn [] (create-fields! (filter #(= "EXTRA" (:name %)) rows))))
            (create-fields! rows))
          warehouse-schema.db/delete-table-workspace-copies-of-tables!
          (fn [table-ids]
            (u/prog1 (delete-copies! table-ids)
              (once! :record (fn [] (warehouse-schema.db/insert-table-workspace-copies!
                                     [{:table_id (first table-ids), :database_id (:id database)}])))))]
         (let [{table-id :id} (copy.tu/record-copy! database "NEW_ONE")]
           (testing "a run records its copy when another writer inserts the Table, a Field or the record first"
             (is (= #{:table :field :record} @raced))
             (is (= {"ID" :type/Integer "EXTRA" :type/Text "MORE" :type/Integer} (columns table-id)))
             (is (= 1 (t2/count :model/TableWorkspaceCopy :table_id table-id))))))))))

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
    "CREATE SCHEMA WS"
    "CREATE TABLE WS.PUBLIC__ORDERS (SAME VARCHAR(30), RETYPED TIMESTAMP)"]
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

(deftest sync-archives-no-table-with-a-copy-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT)"
    "CREATE SCHEMA WS"
    "CREATE TABLE WS.PUBLIC__ORDERS (ID INT)"]
   "ORDERS"
   (fn [database table-id]
     (let [lib-database #(lib.metadata/database (lib-be/application-database-metadata-provider (:id database)))
           archive!     #(mdb/with-stored-rows-scope
                           (#'sync-metadata.tables/archive-tables! (lib-database)))]
       (mdb/with-stored-rows-scope
         (t2/update! :model/Table :id table-id {:active false})
         (t2/update! :model/Table :id table-id {:deactivated_at (.minusDays (java.time.OffsetDateTime/now) 15)}))
       (testing "a Table that a copy keeps active is not archived, whatever time ago production lost it"
         (archive!)
         (is (=? {:name "ORDERS" :active true :archived_at nil} (t2/select-one :model/Table :id table-id))))
       (testing "and is archived once there is no copy of it"
         (table-workspace-copy/delete-all-copies!)
         (archive!)
         (is (some? (t2/select-one-fn :archived_at :model/Table :id table-id))))))))

(deftest statement-counts-do-not-grow-with-the-columns-test
  (copy.tu/do-with-copied-table!
   ["CREATE TABLE PUBLIC.ORDERS (ID INT, C INT)"
    "CREATE SCHEMA WS"
    "CREATE TABLE WS.PUBLIC__ORDERS (ID INT, C INT)"
    "INSERT INTO WS.PUBLIC__ORDERS VALUES (1, 1)"]
   "ORDERS"
   (fn [database table-id]
     (let [counts #(do
                     ;; the first run with new columns inserts their stored rows
                     (copy.tu/record-copy! database "ORDERS")
                     {:record (copy.tu/statement-count (fn [] (copy.tu/record-copy! database "ORDERS")))
                      :renew  (copy.tu/statement-count (fn [] (table-workspace-copy/renew-table-copies! [table-id])))})
           few    (counts)]
       (copy.tu/exec! (:details database)
                      (str "ALTER TABLE WS.PUBLIC__ORDERS ADD COLUMN ("
                           (str/join ", " (map #(str "C" % " INT DEFAULT " %) (range 30)))
                           ")"))
       (is (= few (counts)))
       (is (= 32 (count (columns table-id))))))))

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
     (testing "another worktree reads the same"
       (worktree.tu/with-worktree [worktree-id]
         (is (= [1001.0 1100.0] (value-range (get (mdb/with-worktree-scope worktree-id (fields table-id)) "TOTAL"))))))
     (testing "after another run the values are those of the new copy"
       (copy.tu/exec! (:details database) "UPDATE WS.PUBLIC__ORDERS SET TOTAL = TOTAL + 1000")
       (copy.tu/record-copy! database "ORDERS")
       (is (= [2001.0 2100.0] (value-range (get (fields table-id) "TOTAL"))))))))

(deftest a-sampler-gets-the-place-of-the-copy-test
  (testing "a driver that samples a table by its schema and name, with no query to remap, gets those of the copy"
    (copy.tu/do-with-copied-table!
     warehouse "ORDERS"
     (fn [database table-id]
       (let [sampled   (atom [])
             sample    (mt/original-fn #'table-rows-sample/table-rows-sample)
             places-of (fn [thunk]
                         (reset! sampled [])
                         (mt/with-dynamic-fn-redefs [table-rows-sample/table-rows-sample
                                                     (fn [table & args]
                                                       (swap! sampled conj ((juxt :schema :name) table))
                                                       (apply sample table args))]
                           (thunk))
                         @sampled)]
         (is (= [["WS" "PUBLIC__ORDERS"]] (places-of #(copy.tu/record-copy! database "ORDERS"))))
         (is (= [["WS" "PUBLIC__ORDERS"]]
                (places-of #(workspaces/call-refingerprinting-field (get (fields table-id) "TOTAL")
                                                                    (fn [] (throw (ex-info "Not the copy" {}))))))))))))

(deftest semantic-types-of-a-copy-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [semantic-type #(:semantic_type (get (fields table-id) %))
           stored-type   #(:semantic_type (get (stored-fields table-id) %))
           edit!         #(mt/user-http-request :crowberto :put 200 (str "field/" (:id (get (fields table-id) "EMAIL")))
                                                {:semantic_type %})]
       (testing "a column with production's type keeps production's semantic type"
         (is (= :type/Email (semantic-type "EMAIL"))))
       (testing "a retyped column does not have production's"
         (is (= :type/CreationTimestamp (stored-type "CREATED_AT")))
         (is (not= :type/CreationTimestamp (semantic-type "CREATED_AT"))))
       (testing "a column that only the copy has gets an inferred one, and its stored row none"
         (is (= [:type/Category :type/Latitude] (map semantic-type ["SEGMENT" "LATITUDE"])))
         (is (= [nil nil] (map stored-type ["SEGMENT" "LATITUDE"]))))
       (testing "the one that a person sets wins, none included, also after another run"
         (edit! nil)
         (copy.tu/record-copy! database "ORDERS")
         (is (nil? (semantic-type "EMAIL")))
         (edit! "type/City")
         (copy.tu/record-copy! database "ORDERS")
         (is (= :type/City (semantic-type "EMAIL"))))))))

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
         (is (false? (:preview_display (get copied "NOTE"))))
         (is (true? (:preview_display (get stored "NOTE")))))
       (testing "a column has an interestingness score of what its readers read"
         (is (number? (:dimension_interestingness (get copied "SCORE"))))
         (is (nil? (:dimension_interestingness (get stored "SCORE")))))))))

(deftest a-failed-analysis-does-not-fail-the-run-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [database table-id]
     (let [fail! (fn [& _] (throw (ex-info "It failed" {})))]
       (doseq [[step call-failing] {"the sample"         #(mt/with-dynamic-fn-redefs
                                                            [table-rows-sample/table-rows-sample fail!]
                                                            (%))
                                    "the whole analysis" #(mt/with-dynamic-fn-redefs [analyze/table-analysis fail!]
                                                            (%))}]
         (testing (str step " fails")
           (copy.tu/record-copy! database "ORDERS")
           (is (some? (:fingerprint (get (fields table-id) "TOTAL"))))
           (mt/with-log-messages-for-level [oss-messages [metabase :warn] ee-messages [metabase-enterprise :warn]]
             (call-failing
              #(is (= table-id (:id (copy.tu/record-copy! database "ORDERS")))))
             (is (some #(re-find #"It failed" (:message %)) (concat (oss-messages) (ee-messages)))))
           (testing "readers see no fingerprint of production, nor of the copy before"
             (is (nil? (:fingerprint (get (fields table-id) "TOTAL")))))
           (testing "production's is stored"
             (is (= [1.0 100.0] (value-range (get (stored-fields table-id) "TOTAL")))))))))))

(deftest analysis-leaves-out-what-is-not-of-the-copy-test
  (mt/with-temporary-setting-values [data-sensitivity-scan-enabled true]
    (copy.tu/do-with-warehouse!
     ["CREATE SCHEMA WS"
      "CREATE TABLE WS.PUBLIC__USERS AS
       SELECT X AS ID, 'u' || X || '@example.com' AS EMAIL FROM SYSTEM_RANGE(1, 50)"]
     (fn [database]
       (copy.tu/remap! database "USERS")
       (let [{table-id :id} (copy.tu/record-copy! database "USERS")]
         (is (some? (:fingerprint (get (fields table-id) "EMAIL"))))
         (mdb/with-stored-rows-scope
           (is (nil? (t2/select-one-fn :entity_type :model/Table :id table-id)))
           (is (nil? (:data_sensitivity (get (fields table-id) "EMAIL"))))))))))

(deftest refingerprinting-a-copied-field-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [_database table-id]
     (let [coerce!  (fn [strategy]
                      (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [thunk] (thunk))]
                        (mt/user-http-request :crowberto :put 200 (str "field/" (:id (get (fields table-id) "TOTAL")))
                                              {:coercion_strategy strategy})))
           earliest #(get-in % ["TOTAL" :fingerprint :type :type/DateTime :earliest])]
       (testing "a new fingerprint for a Field whose type a user changed is of the copy, and on its record only"
         (coerce! "Coercion/UNIXSeconds->DateTime")
         (is (= "1970-01-01T00:16:41Z" (earliest (fields table-id))))
         (is (= [1.0 100.0] (value-range (get (stored-fields table-id) "TOTAL")))))))))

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

;;; ------------------------------------------ Analysis and a later change ------------------------------------------

(defn- call-changing-before-save!
  "Call `analyze!` with `change!` called once between the sample and the save of what the analysis found."
  [change! analyze!]
  (let [changed? (atom false)
        update!  (mt/original-fn #'table-workspace-copy/update-analysis!)]
    (mt/with-dynamic-fn-redefs [table-workspace-copy/update-analysis!
                                (fn [& args]
                                  (when (compare-and-set! changed? false true)
                                    (change!))
                                  (apply update! args))]
      (analyze!))
    (is (true? @changed?))))

(deftest an-analysis-leaves-later-records-alone-test
  (doseq [[analysis analyze!] {"of the run before it" (fn [database _table-id]
                                                        (copy.tu/record-copy! database "ORDERS"))
                               "of one column"        (fn [_database table-id]
                                                        (workspaces/call-refingerprinting-field
                                                         (get (fields table-id) "TOTAL")
                                                         (fn [] (throw (ex-info "Not the copy" {})))))}]
    (testing (str "an analysis " analysis)
      (testing "that ends after a later run leaves the records of that run as they are"
        (copy.tu/do-with-copied-table!
         warehouse "ORDERS"
         (fn [database table-id]
           (call-changing-before-save! (fn []
                                         (copy.tu/exec! (:details database)
                                                        "UPDATE WS.PUBLIC__ORDERS SET TOTAL = 7000 + ID")
                                         (copy.tu/record-copy! database "ORDERS"))
                                       #(analyze! database table-id))
           (is (= [7001.0 7100.0] (value-range (get (fields table-id) "TOTAL")))))))
      (testing "that ends after the records were deleted makes none"
        (copy.tu/do-with-copied-table!
         warehouse "ORDERS"
         (fn [database table-id]
           (call-changing-before-save! #(table-workspace-copy/delete-copies-of-databases! [(:id database)])
                                       #(analyze! database table-id))
           (is (zero? (t2/count :model/FieldWorkspaceCopy)))
           (is (= [1.0 100.0] (value-range (get (fields table-id) "TOTAL"))))))))))

(deftest analysis-updates-test
  (copy.tu/do-with-copied-table!
   warehouse "ORDERS"
   (fn [_database table-id]
     (let [total-id (:id (get (fields table-id) "TOTAL"))
           update!  (fn [field-id changes]
                      (table-workspace-copy/update-analysis! [(assoc changes :id field-id)] nil))]
       (testing "a column that only the stored row has is refused"
         (is (thrown-with-msg? ExceptionInfo #"Invalid input"
                               (update! total-id {:fingerprint_version 3 :display_name "Other"}))))
       (testing "the columns that are not in the update stay"
         (update! total-id {:preview_display false})
         (is (=? {:name "TOTAL" :fingerprint map? :preview_display false :active true}
                 (get (fields table-id) "TOTAL"))))
       (testing "a Field with no record, as a nested one, is left alone"
         (mt/with-temp [:model/Field {nested-id :id} {:table_id table-id :parent_id total-id :name "NESTED"}]
           (update! nested-id {:fingerprint_version 99})
           (is (not= 99 (t2/select-one-fn :fingerprint_version :model/Field :id nested-id)))))
       (testing "a failed save keeps the records"
         (mt/with-dynamic-fn-redefs [warehouse-schema.db/insert-field-workspace-copies!
                                     (fn [_] (throw (ex-info "It failed" {})))]
           (is (thrown-with-msg? ExceptionInfo #"It failed" (update! total-id {:fingerprint_version 3}))))
         (is (= 1 (t2/count :model/FieldWorkspaceCopy :field_id total-id))))))))
