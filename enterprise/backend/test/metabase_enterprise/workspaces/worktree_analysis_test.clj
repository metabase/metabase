(ns metabase-enterprise.workspaces.worktree-analysis-test
  "What Metabase derives from a table that a remote sync worktree has a copy of: its flags, fingerprints, semantic types
  and list widgets describe the copy in that worktree, and the production table in every other one."
  (:require
   [clojure.test :refer [deftest is testing use-fixtures]]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase-enterprise.workspaces.worktree-test-util :as ws.worktree.tu]
   [metabase.app-db.core :as mdb]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor :as qp]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.sync.analyze :as analyze]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.core :as sync]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.updates :as sync.updates]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.quick-task :as quick-task]
   [metabase.warehouse-schema.db :as warehouse-schema.db]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [toucan2.core :as t2])
  (:import
   (clojure.lang ExceptionInfo)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db :test-users))

(def ^:private warehouse
  "A production table, and a copy of it with another range, no keys, a retyped column, and columns of its own."
  ["CREATE TABLE PUBLIC.ORDERS (ID INT GENERATED ALWAYS AS IDENTITY PRIMARY KEY, TOTAL INT DEFAULT 7 NOT NULL,
                                CREATED_AT TIMESTAMP, EMAIL VARCHAR(40))"
   "INSERT INTO PUBLIC.ORDERS (TOTAL, CREATED_AT, EMAIL)
    SELECT X, TIMESTAMP '2024-01-01 00:00:00', 'user' || X || '@example.com' FROM SYSTEM_RANGE(1, 100)"
   "CREATE SCHEMA WS_A"
   "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, TOTAL INT, CREATED_AT VARCHAR(20), EMAIL VARCHAR(40), SCORE INT,
                                      SEGMENT VARCHAR(10), NOTE VARCHAR(100), LATITUDE DOUBLE PRECISION)"
   "INSERT INTO WS_A.PUBLIC__ORDERS
    SELECT X, 1000 + X, 'day ' || X, 'user' || X || '@example.com', 10 * X,
           CASE WHEN MOD(X, 2) = 0 THEN 'even' ELSE 'odd' END, REPEAT('n', 80) || X, 45.5
    FROM SYSTEM_RANGE(1, 100)"])

(defn- do-with-copied-orders!
  "Call `f` with a synced Database of [[warehouse]], a worktree that has recorded its copy of ORDERS, and the id of the
  Table."
  [f]
  (mt/with-premium-features #{:workspaces :transforms-basic}
    (ws.worktree.tu/do-with-warehouse!
     warehouse
     (fn [database]
       (sync/sync-database! (:id database))
       (worktree.tu/with-worktree [worktree-id]
         (ws.worktree.tu/own-workspace! worktree-id database "WS_A")
         (ws.worktree.tu/remap! worktree-id database "WS_A" "ORDERS")
         (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
         (f database worktree-id (t2/select-one-pk :model/Table :db_id (:id database) :name "ORDERS")))))))

(defn- fields
  "The Fields of the Table with `table-id` by name, as the worktree with `worktree-id` reads them."
  [worktree-id table-id]
  (mdb/with-worktree-scope worktree-id
    (t2/select-fn->fn :name identity :model/Field :table_id table-id)))

(defn- value-range [field]
  ((juxt :min :max) (get-in field [:fingerprint :type :type/Number])))

(deftest the-sample-of-a-copied-table-reads-the-copy-test
  (testing "the sample that fingerprints come from reads the worktree's copy"
    (do-with-copied-orders!
     (fn [_database worktree-id table-id]
       (let [least-total (fn [worktree-id]
                           (let [total (get (fields worktree-id table-id) "TOTAL")]
                             (mdb/with-worktree-scope worktree-id
                               (driver/table-rows-sample :h2 (t2/select-one :model/Table :id table-id) [total]
                                                         (constantly (fn ([] Long/MAX_VALUE)
                                                                       ([acc] acc)
                                                                       ([acc [v]] (min acc v))))
                                                         {}))))]
         (is (= 1001 (least-total worktree-id)))
         (is (= 1 (least-total mdb/default-worktree-id))))))))

(deftest a-sampler-gets-the-place-of-the-copy-test
  (testing "a driver that samples a table by its schema and name, with no query to remap, gets those of the copy"
    (do-with-copied-orders!
     (fn [database worktree-id _table-id]
       (let [sampled (atom [])
             sample  (mt/original-fn #'table-rows-sample/table-rows-sample)]
         (mt/with-dynamic-fn-redefs [table-rows-sample/table-rows-sample
                                     (fn [table & args]
                                       (swap! sampled conj ((juxt :schema :name) table))
                                       (apply sample table args))]
           (ws.worktree.tu/record-copy! worktree-id database "ORDERS"))
         (is (= [["WS_A" "PUBLIC__ORDERS"]] @sampled)))))))

(deftest fingerprints-describe-the-copy-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (testing "a column that production also has shows the range of the copy, and production's in the default worktree"
       (is (= [1001.0 1100.0] (value-range (get (fields worktree-id table-id) "TOTAL"))))
       (is (= [1.0 100.0] (value-range (get (fields mdb/default-worktree-id table-id) "TOTAL")))))
     (testing "a numeric column that only the copy has can be binned"
       (is (= 100
              (mdb/with-worktree-scope worktree-id
                (let [mp    (lib-be/application-database-metadata-provider (:id database))
                      score (lib.metadata/field mp (:id (get (fields worktree-id table-id) "SCORE")))]
                  (->> (-> (lib/query mp (lib.metadata/table mp table-id))
                           (lib/aggregate (lib/count))
                           (lib/breakout (lib/with-binning score {:strategy :default})))
                       qp/process-query
                       mt/rows
                       (transduce (map last) +)))))))
     (testing "analysis of the copy is finished"
       (is (every? :last_analyzed (vals (select-keys (fields worktree-id table-id) ["TOTAL" "SCORE" "SEGMENT"])))))
     (testing "after another run the values are those of the new copy"
       (ws.worktree.tu/exec! (:details database) "UPDATE WS_A.PUBLIC__ORDERS SET TOTAL = TOTAL + 1000")
       (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
       (is (= [2001.0 2100.0] (value-range (get (fields worktree-id table-id) "TOTAL"))))))))

(deftest semantic-types-of-a-copy-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (let [semantic-types (fn [worktree-id]
                            (update-vals (fields worktree-id table-id) :semantic_type))
           email-id       (:id (get (fields mdb/default-worktree-id table-id) "EMAIL"))
           edit!          (fn [worktree-id semantic-type]
                            (mt/user-http-request :crowberto :put 200 (str "field/" email-id)
                                                  (worktree.tu/worktree-request-options worktree-id)
                                                  {:semantic_type semantic-type}))]
       (testing "a column with production's type keeps production's semantic type"
         (is (= :type/Email (get (semantic-types worktree-id) "EMAIL"))))
       (testing "a retyped column does not have production's"
         (is (= :type/CreationTimestamp (get (semantic-types mdb/default-worktree-id) "CREATED_AT")))
         (is (not= :type/CreationTimestamp (get (semantic-types worktree-id) "CREATED_AT"))))
       (testing "a column that only the copy has gets an inferred one, in the worktree only"
         (is (= {"SEGMENT" :type/Category "LATITUDE" :type/Latitude}
                (select-keys (semantic-types worktree-id) ["SEGMENT" "LATITUDE"])))
         (is (= {"SEGMENT" nil "LATITUDE" nil}
                (select-keys (semantic-types mdb/default-worktree-id) ["SEGMENT" "LATITUDE"]))))
       (testing "the one that a person sets in the default worktree is inherited, none included"
         (edit! mdb/default-worktree-id nil)
         (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
         (is (nil? (get (semantic-types worktree-id) "EMAIL")))
         (edit! mdb/default-worktree-id "type/City")
         (is (= :type/City (get (semantic-types worktree-id) "EMAIL"))))
       (testing "until the worktree sets its own"
         (edit! worktree-id "type/Name")
         (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
         (is (= :type/Name (get (semantic-types worktree-id) "EMAIL")))
         (is (= :type/City (get (semantic-types mdb/default-worktree-id) "EMAIL"))))))))

(deftest list-widget-of-a-copy-test
  (do-with-copied-orders!
   (fn [_database worktree-id table-id]
     (let [copy-fields (fields worktree-id table-id)]
       (testing "a text column that only the copy has gets a list of its values"
         (is (= :auto-list (:has_field_values (get copy-fields "SEGMENT"))))
         (is (= [["even"] ["odd"]]
                (:values (mt/user-http-request :crowberto :get 200
                                               (format "field/%d/values" (:id (get copy-fields "SEGMENT")))
                                               (worktree.tu/worktree-request-options worktree-id))))))
       (testing "a column that the copy retyped from a timestamp to text gets one, which production has not"
         (is (= :auto-list (:has_field_values (get copy-fields "CREATED_AT"))))
         (is (nil? (:has_field_values (get (fields mdb/default-worktree-id table-id) "CREATED_AT")))))
       (testing "long text is marked as not for display, in the worktree only"
         (is (false? (:preview_display (get copy-fields "NOTE"))))
         (is (true? (:preview_display (get (fields mdb/default-worktree-id table-id) "NOTE")))))
       (testing "each worktree has an interestingness score of what it reads"
         (is (number? (:dimension_interestingness (get copy-fields "SCORE"))))
         (is (nil? (:dimension_interestingness (get (fields mdb/default-worktree-id table-id) "SCORE")))))))))

(deftest flags-of-a-copy-test
  (do-with-copied-orders!
   (fn [_database worktree-id table-id]
     (let [flags (fn [worktree-id column]
                   (into {} (select-keys (get (fields worktree-id table-id) column)
                                         [:database_is_pk :database_is_nullable :database_is_auto_increment
                                          :database_required :database_default])))]
       (testing "the default worktree shows the keys and defaults of the production table"
         (is (=? {:database_is_pk true :database_is_auto_increment true}
                 (flags mdb/default-worktree-id "ID")))
         (is (=? {:database_default "7"} (flags mdb/default-worktree-id "TOTAL"))))
       (testing "the worktree shows that its copy has none"
         (is (=? {:database_is_pk not :database_is_nullable true :database_is_auto_increment false}
                 (flags worktree-id "ID")))
         (is (=? {:database_default nil :database_required false} (flags worktree-id "TOTAL"))))))))

(deftest a-run-records-the-flags-of-its-columns-test
  (testing "a run records which columns of its copy are generated or partition the table"
    (do-with-copied-orders!
     (fn [database worktree-id table-id]
       (ws.worktree.tu/exec! (:details database)
                             "DROP TABLE WS_A.PUBLIC__ORDERS"
                             "CREATE TABLE WS_A.PUBLIC__ORDERS (ID INT, TOTAL INT GENERATED ALWAYS AS (ID * 2))")
       (let [describe (mt/original-fn #'fetch-metadata/table-fields-metadata)]
         ;; no H2 table has partitions
         (mt/with-dynamic-fn-redefs [fetch-metadata/table-fields-metadata
                                     (fn [& args]
                                       (into #{}
                                             (map #(assoc % :database-partitioned (= "ID" (:name %))))
                                             (apply describe args)))]
           (ws.worktree.tu/record-copy! worktree-id database "ORDERS")))
       (let [flags (fn [worktree-id]
                     (update-vals (select-keys (fields worktree-id table-id) ["ID" "TOTAL"])
                                  (juxt (comp boolean :database_is_generated) (comp boolean :database_partitioned))))]
         (is (= {"ID" [false false] "TOTAL" [false false]} (flags mdb/default-worktree-id)))
         (is (= {"ID" [false true] "TOTAL" [true false]} (flags worktree-id))))))))

(deftest a-failed-analysis-does-not-fail-the-run-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (doseq [[step redefs]
             [["the sample"
               {#'table-rows-sample/table-rows-sample (fn [& _] (throw (ex-info "It failed" {})))}]
              ["the whole analysis"
               {#'analyze/analyze-worktree-copy! (fn [_] (throw (ex-info "It failed" {})))}]]]
       (testing (str step " fails")
         (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
         (is (some? (:fingerprint (get (fields worktree-id table-id) "TOTAL"))))
         (mt/with-log-messages-for-level [messages [metabase.sync :warn]]
           (with-redefs-fn redefs
             #(is (= table-id (:id (ws.worktree.tu/record-copy! worktree-id database "ORDERS")))))
           (is (some #(re-find #"It failed" (:message %)) (messages))))
         (testing "the worktree has no fingerprint of production, nor of the copy before"
           (is (nil? (:fingerprint (get (fields worktree-id table-id) "TOTAL")))))
         (testing "production's is there"
           (is (= [1.0 100.0] (value-range (get (fields mdb/default-worktree-id table-id) "TOTAL"))))))))))

(deftest analysis-of-a-copy-changes-no-shared-row-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (let [shared-rows #(mdb/with-default-worktree-scope
                          [(t2/select :model/Table :db_id (:id database))
                           (t2/select :model/Field :table_id table-id {:order-by [[:id :asc]]})])
           before      (shared-rows)]
       (ws.worktree.tu/do-with-unexpected-shared-writes
        (fn [unexpected-writes]
          (ws.worktree.tu/record-copy! worktree-id database "ORDERS")
          (is (= #{} (unexpected-writes)))))
       (is (= before (shared-rows)))))))

(deftest field-updates-in-a-worktree-test
  (do-with-copied-orders!
   (fn [database worktree-id table-id]
     (let [total-id (:id (get (fields worktree-id table-id) "TOTAL"))
           update!  (fn [changes]
                      (mdb/with-worktree-scope worktree-id
                        (sync.updates/update-fields! [(assoc changes :id total-id)])))
           before   (get (fields mdb/default-worktree-id table-id) "TOTAL")]
       (testing "a column that only the shared row has is refused"
         (is (thrown-with-msg? ExceptionInfo #"only the analysis"
                               (update! {:fingerprint_version 3 :display_name "Other"}))))
       (testing "the columns of a row that are not in the update stay"
         (update! {:semantic_type :type/Income})
         (is (=? {:name "TOTAL" :fingerprint map? :semantic_type :type/Income :active true}
                 (get (fields worktree-id table-id) "TOTAL"))))
       (testing "a Field that the worktree has no copy of is left alone"
         (mt/with-temp [:model/Field {nested-id :id} {:table_id table-id :parent_id total-id :name "NESTED"}]
           (mdb/with-worktree-scope worktree-id
             (sync.updates/update-fields! [{:id nested-id :fingerprint_version 99}]))
           (is (not= 99 (t2/select-one-fn :fingerprint_version :model/Field :id nested-id)))))
       (testing "the shared row does not change"
         (is (= before (get (fields mdb/default-worktree-id table-id) "TOTAL"))))
       (testing "the number of statements does not grow with the columns of the copy"
         (let [statements #(ws.worktree.tu/statement-count
                            (fn [] (ws.worktree.tu/record-copy! worktree-id database "ORDERS")))
               few        (statements)]
           (ws.worktree.tu/exec! (:details database)
                                 (str "ALTER TABLE WS_A.PUBLIC__ORDERS ADD COLUMN ("
                                      (apply str (interpose ", " (map #(str "C" % " INT DEFAULT " %) (range 30))))
                                      ")"))
           ;; the first run with them inserts their shared rows
           (statements)
           (is (= few (statements)))))))))

(deftest refingerprinting-a-field-in-a-worktree-test
  (testing "a new fingerprint for a Field whose type a worktree changed"
    (do-with-copied-orders!
     (fn [_database worktree-id table-id]
       (let [coerce!         (fn [worktree-id]
                               (mt/with-dynamic-fn-redefs [quick-task/submit-task! (fn [thunk] (thunk))]
                                 (mt/user-http-request :crowberto :put 200
                                                       (str "field/" (:id (get (fields worktree-id table-id) "TOTAL")))
                                                       (worktree.tu/worktree-request-options worktree-id)
                                                       {:coercion_strategy "Coercion/UNIXSeconds->DateTime"})))
             fingerprint     #(:fingerprint (get (fields % table-id) "TOTAL"))
             production      (fingerprint mdb/default-worktree-id)]
         (testing "is of the worktree's copy, and goes to the worktree only"
           (coerce! worktree-id)
           (is (=? {:type {:type/DateTime {:earliest "1970-01-01T00:16:41Z"}}} (fingerprint worktree-id)))
           (is (= production (fingerprint mdb/default-worktree-id))))
         (testing "is not made in a worktree that reads the production table, whose fingerprint every worktree reads"
           (worktree.tu/with-worktree [other-id]
             (coerce! other-id)
             (is (= production (fingerprint other-id) (fingerprint mdb/default-worktree-id)))))
         (testing "is made in the default worktree"
           (coerce! mdb/default-worktree-id)
           (is (=? {:type {:type/DateTime {:earliest "1970-01-01T00:00:01Z"}}}
                   (fingerprint mdb/default-worktree-id)))))))))

(defn- update-total-with-change!
  "Store an analysis of the Field TOTAL in the worktree with `worktree-id`, calling `change!`, which changes the copy
  records, `:after` that, or `:during` it: before it locks the records."
  [worktree-id table-id when-changed change!]
  (let [total-id    (:id (get (fields worktree-id table-id) "TOTAL"))
        changed?    (atom false)
        change-once #(when (compare-and-set! changed? false true)
                       (change!))
        read-ids    (mt/original-fn #'warehouse-schema.db/table-ids-of-fields)]
    (mt/with-dynamic-fn-redefs [warehouse-schema.db/table-ids-of-fields
                                (fn [field-ids]
                                  (let [table-ids (read-ids field-ids)]
                                    (when (= :during when-changed)
                                      (change-once))
                                    table-ids))]
      (mdb/with-worktree-scope worktree-id
        (sync.updates/update-fields! [{:id total-id :preview_display false}]))
      (when (= :after when-changed)
        (change-once)))
    (is (true? @changed?))))

(deftest an-analysis-leaves-deleted-copy-records-deleted-test
  (doseq [when-deleted [:after :during]]
    (testing (format "a workspace deleted %s the analysis of a copy leaves no record of its Fields" (name when-deleted))
      (do-with-copied-orders!
       (fn [_database worktree-id table-id]
         (let [field-copies #(mdb/with-worktree-scope worktree-id
                               (t2/select-fn-set :name :model/FieldWorkspaceCopy))]
           (is (contains? (field-copies) "TOTAL"))
           (update-total-with-change! worktree-id table-id when-deleted
                                      #(mdb/with-worktree-scope worktree-id
                                         (ws/clear-current-workspace!)))
           (is (empty? (field-copies)))))))))

(deftest an-analysis-keeps-the-copy-records-of-a-later-run-test
  (doseq [when-run [:after :during]]
    (testing (format "a run that retypes a column %s the analysis of the copy before keeps its records" (name when-run))
      (do-with-copied-orders!
       (fn [database worktree-id table-id]
         (is (= :type/Integer (:base_type (get (fields worktree-id table-id) "TOTAL"))))
         (is (= :type/Text
                (try
                  (update-total-with-change! worktree-id table-id when-run
                                             (fn []
                                               (ws.worktree.tu/exec! (:details database)
                                                                     "ALTER TABLE WS_A.PUBLIC__ORDERS
                                                                      ALTER COLUMN TOTAL VARCHAR(20)")
                                               (ws.worktree.tu/record-copy! worktree-id database "ORDERS")))
                  (:base_type (get (fields worktree-id table-id) "TOTAL"))
                  (catch Exception e
                    (ex-message e))))))))))

(deftest an-analysis-leaves-the-copy-of-a-later-run-alone-test
  (testing "a run that ends between the sample and the save of an earlier analysis keeps its own fingerprints"
    (doseq [[analysis analyze!]
            {"of the run before it" (fn [database worktree-id _table-id]
                                      (ws.worktree.tu/record-copy! worktree-id database "ORDERS"))
             "of one column"        (fn [_database worktree-id table-id]
                                      (mdb/with-worktree-scope worktree-id
                                        (sync/refingerprint-field!
                                         (t2/select-one :model/Field :table_id table-id :name "TOTAL"))))}]
      (testing analysis
        (do-with-copied-orders!
         (fn [database worktree-id table-id]
           (let [update! (mt/original-fn #'table-workspace-copy/update-analysis!)
                 ran?    (atom false)]
             (mt/with-dynamic-fn-redefs [table-workspace-copy/update-analysis!
                                         (fn [& args]
                                           (when (compare-and-set! ran? false true)
                                             (ws.worktree.tu/exec! (:details database)
                                                                   "UPDATE WS_A.PUBLIC__ORDERS SET TOTAL = 7000 + ID")
                                             (ws.worktree.tu/record-copy! worktree-id database "ORDERS"))
                                           (apply update! args))]
               (analyze! database worktree-id table-id))
             (is (true? @ran?))
             (is (<= 7000 (first (value-range (get (fields worktree-id table-id) "TOTAL"))))))))))))

(deftest analysis-of-a-table-that-only-the-copy-has-test
  (testing "analysis of a copy saves nothing on the shared rows that sync has never classified"
    (mt/with-temporary-setting-values [data-sensitivity-scan-enabled true]
      (do-with-copied-orders!
       (fn [database worktree-id _table-id]
         (ws.worktree.tu/exec! (:details database)
                               "CREATE TABLE WS_A.PUBLIC__USERS AS
                                SELECT X AS ID, 'u' || X || '@example.com' AS EMAIL FROM SYSTEM_RANGE(1, 50)")
         (ws.worktree.tu/remap! worktree-id database "WS_A" "USERS")
         (ws.worktree.tu/record-copy! worktree-id database "USERS")
         (let [table (t2/select-one :model/Table :db_id (:id database) :name "USERS")]
           (is (some? (:fingerprint (get (fields worktree-id (:id table)) "EMAIL"))))
           (is (nil? (:entity_type table)))
           (is (nil? (:data_sensitivity (t2/select-one :model/Field :table_id (:id table) :name "EMAIL"))))))))))

(deftest a-refingerprint-samples-the-place-of-the-copy-test
  (do-with-copied-orders!
   (fn [_database worktree-id table-id]
     (let [places (atom [])]
       (mt/with-dynamic-fn-redefs [sync.fingerprint/refingerprint-field! (fn [_field table]
                                                                           (swap! places conj (select-keys table [:schema :name]))
                                                                           nil)]
         (mdb/with-worktree-scope worktree-id
           (sync/refingerprint-field! (t2/select-one :model/Field :table_id table-id :name "TOTAL"))))
       (is (= [{:schema "WS_A" :name "PUBLIC__ORDERS"}] @places))))))

(deftest a-failed-save-of-the-analysis-keeps-the-copy-records-test
  (do-with-copied-orders!
   (fn [_database worktree-id table-id]
     (mdb/with-worktree-scope worktree-id
       (let [field-id (t2/select-one-pk :model/Field :table_id table-id :name "TOTAL")
             records  #(t2/count :model/FieldWorkspaceCopy :field_id field-id)]
         (is (= 1 (records)))
         (mt/with-dynamic-fn-redefs [warehouse-schema.db/insert-field-workspace-copies!
                                     (fn [_] (throw (ex-info "It failed" {})))]
           (is (thrown-with-msg? ExceptionInfo #"It failed"
                                 (sync.updates/update-fields! [{:id field-id :fingerprint_version 3}]))))
         (is (= 1 (records))))))))
