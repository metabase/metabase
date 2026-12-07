(ns metabase.transforms.util-test
  "Tests for transform utility functions."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.transforms.util-test]}}}}}}
  (:require
   [clojure.test :refer :all]
   [metabase.analytics-interface.core :as analytics]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.permissions.core :as perms]
   [metabase.permissions.data-permissions :as data-perms]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.canceling :as transforms.canceling]
   [metabase.transforms.instrumentation :as transforms.instrumentation]
   [metabase.transforms.models.transform :as transform]
   [metabase.transforms.models.transform-run :as transform-run]
   [metabase.transforms.util :as transforms.u]
   [metabase.util :as u]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(def ^:private base-transform
  {:name "t" :target {:type "table" :name "t"} :source {:type :python :source-tables [] :body "pass"}})

(deftest is-temp-transform-tables-test
  (mt/with-premium-features #{:hosting :transforms-basic}
    (testing "tables with schema"
      (let [table-with-schema    {:name (name (driver.u/temp-table-name :postgres :schema/orders))}
            table-without-schema {:name (name (driver.u/temp-table-name :postgres :orders))}]
        (is (true? (transforms.u/is-temp-transform-table? table-with-schema)))
        (is (true? (transforms.u/is-temp-transform-table? table-without-schema)))))))

;;; ------------------------------------------------------------
;;; Filter xf tests
;;; ------------------------------------------------------------

(def ^:private source-column
  {:lib/type :metadata/column :name "id" :base-type :type/Integer})

(deftest ^:parallel matching-timestamp?-test
  (testing "matching-timestamp? checks if a timestamp falls within a date range [start, end)"
    (let [job-row             (fn [timestamp] {:id 1 :last_run {:id 1 :start_time timestamp}})
          matching-timestamp? #'transforms-base.u/matching-timestamp?
          field-path          [:last_run :start_time]
          range-jan-feb       {:start "2024-01-01T00:00:00Z" :end "2024-02-01T00:00:00Z"}
          range-start-only    {:start "2024-01-01T00:00:00Z" :end nil}
          range-end-only      {:start nil :end "2024-02-01T00:00:00Z"}]
      (testing "with both start and end bounds"
        (are [expected timestamp]
             (= expected (matching-timestamp? (job-row timestamp) field-path range-jan-feb))
          nil   nil                       ; missing field returns nil
          true  "2024-01-15T12:00:00Z"    ; timestamp in middle of range
          false "2023-12-15T12:00:00Z"    ; timestamp before range
          false "2024-02-15T12:00:00Z"    ; timestamp after range
          true  "2024-01-01T00:00:00Z"    ; start boundary is inclusive
          true  "2024-02-01T00:00:00Z"))  ; end boundary is inclusive too 🤷

      (testing "with only start bound"
        (are [expected timestamp]
             (= expected (matching-timestamp? (job-row timestamp) field-path range-start-only))
          true  "2024-01-15T12:00:00Z"    ; timestamp after start
          true  "2024-02-15T12:00:00Z"    ; any timestamp after start
          false "2023-12-15T12:00:00Z"))  ; timestamp before start

      (testing "with only end bound"
        (are [expected timestamp]
             (= expected (matching-timestamp? (job-row timestamp) field-path range-end-only))
          true  "2024-01-15T12:00:00Z"    ; timestamp before end
          true  "2023-12-15T12:00:00Z"    ; any timestamp before end
          false "2024-02-15T12:00:00Z"))  ; timestamp after end

      (testing "returns nil when field value is missing"
        (are [job] (nil? (matching-timestamp? job field-path range-jan-feb))
          {:id 1}
          {:id 1 :name "job"})))))

;;; ------------------------------------------------- Source Table Resolution Tests ----------------------------------

(deftest batch-lookup-table-ids-test
  (testing "batch-lookup-table-ids looks up table IDs from ref maps"
    (mt/with-temp [:model/Database db {}
                   :model/Table    t1 {:db_id (:id db) :name "table_one" :schema nil}
                   :model/Table    t2 {:db_id (:id db) :name "table_two" :schema "my_schema"}]
      (testing "returns nil for empty input"
        (is (nil? (transforms-base.u/batch-lookup-table-ids [])))
        (is (nil? (transforms-base.u/batch-lookup-table-ids nil))))
      (testing "looks up table without schema"
        (let [refs [{:alias "t" :database_id (:id db) :schema nil :table "table_one"}]
              result (transforms-base.u/batch-lookup-table-ids refs)]
          (is (= {[(:id db) nil "table_one"] (:id t1)} result))))
      (testing "looks up table with schema"
        (let [refs [{:alias "t" :database_id (:id db) :schema "my_schema" :table "table_two"}]
              result (transforms-base.u/batch-lookup-table-ids refs)]
          (is (= {[(:id db) "my_schema" "table_two"] (:id t2)} result))))
      (testing "handles mixed refs with and without schema"
        (let [refs [{:alias "t" :database_id (:id db) :schema nil :table "table_one"}
                    {:alias "t" :database_id (:id db) :schema "my_schema" :table "table_two"}]
              result (transforms-base.u/batch-lookup-table-ids refs)]
          (is (= {[(:id db) nil "table_one"] (:id t1)
                  [(:id db) "my_schema" "table_two"] (:id t2)}
                 result))))
      (testing "returns empty for non-existent table"
        (let [refs [{:alias "t" :database_id (:id db) :schema nil :table "nonexistent"}]
              result (transforms-base.u/batch-lookup-table-ids refs)]
          (is (= {} result)))))))

(deftest normalize-source-tables-test
  (testing "normalize-source-tables enriches vec entries"
    (mt/with-temp [:model/Database db {}
                   :model/Table    t1 {:db_id (:id db) :name "existing_table" :schema nil}]
      (testing "enriches entry with table_id but no table metadata"
        (let [result (transforms-base.u/normalize-source-tables [{:alias "t" :table_id (:id t1)}])
              entry  (first result)]
          (is (= (:id db) (:database_id entry)))
          (is (= "existing_table" (:table entry)))
          (is (= (:id t1) (:table_id entry)))))
      (testing "throws for non-existent table_id"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tables not found for ids: 999999"
                              (transforms-base.u/normalize-source-tables [{:alias "t" :table_id 999999}]))))
      (testing "populates table_id for existing table ref"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema nil :table "existing_table"}]
              result (transforms-base.u/normalize-source-tables source-tables)]
          (is (= (:id t1) (:table_id (first result))))))
      (testing "preserves existing table_id when table metadata present"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema nil :table "existing_table" :table_id 999}]
              result (transforms-base.u/normalize-source-tables source-tables)]
          (is (= 999 (:table_id (first result))))))
      (testing "leaves :table_id nil for non-existent table ref"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema nil :table "nonexistent"}]
              result (transforms-base.u/normalize-source-tables source-tables)]
          (is (nil? (:table_id (first result))))))
      (testing "handles entries needing different kinds of enrichment"
        (let [source-tables [{:alias "t1" :table_id (:id t1)}
                             {:alias "t2" :database_id (:id db) :schema nil :table "existing_table"}]
              result (transforms-base.u/normalize-source-tables source-tables)]
          (is (= "existing_table" (:table (first result))))
          (is (= (:id t1) (:table_id (first result))))
          (is (= (:id t1) (:table_id (second result)))))))))

(deftest resolve-source-tables-test
  (testing "resolve-source-tables returns entries with :table_id filled in"
    (mt/with-temp [:model/Database db {}
                   :model/Table    t1 {:db_id (:id db) :name "table_one" :schema nil}
                   :model/Table    t2 {:db_id (:id db) :name "table_two" :schema nil}]
      (testing "resolves entry with table_id"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema nil :table "table_one" :table_id (:id t1)}]
              result        (transforms-base.u/resolve-source-tables source-tables)]
          (is (= (:id t1) (:table_id (first result))))))
      (testing "looks up table_id for entry without it"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema nil :table "table_one"}]
              result        (transforms-base.u/resolve-source-tables source-tables)]
          (is (= (:id t1) (:table_id (first result))))))
      (testing "throws for non-existent table"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema nil :table "nonexistent"}]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tables not found: nonexistent"
                                (transforms-base.u/resolve-source-tables source-tables)))))
      (testing "throws with schema in error message"
        (let [source-tables [{:alias "t" :database_id (:id db) :schema "my_schema" :table "nonexistent"}]]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Tables not found: my_schema\.nonexistent"
                                (transforms-base.u/resolve-source-tables source-tables)))))
      (testing "handles multiple entries"
        (let [source-tables [{:alias "t1" :table_id (:id t1) :database_id (:id db) :schema nil}
                             {:alias "t2" :database_id (:id db) :schema nil :table "table_two"}]
              result        (transforms-base.u/resolve-source-tables source-tables)]
          (is (= (:id t1) (:table_id (first result))))
          (is (= (:id t2) (:table_id (second result)))))))))

;;; --------------------------------------- Query source reference permissions ---------------------------------------

(defn- card-tag
  [card-id]
  (let [tag (str "#" card-id)]
    {:id tag, :name tag, :display-name tag, :type :card, :card-id card-id}))

(defn- table-tag
  [tag-name table-id]
  {:id tag-name, :name tag-name, :display-name tag-name, :type :table, :table-id table-id})

(defn- native-source
  "A `:query` transform source whose SQL carries `tags`."
  [db-id sql tags]
  {:type  :query
   :query (-> (lib/native-query (lib-be/application-database-metadata-provider db-id) sql)
              (lib/with-template-tags (into {} (map (juxt :name identity)) tags)))})

;;; `mt/with-current-user` resolves the user's permissions once for the whole body, so each phase below grants or
;;; revokes first and enters it after, rather than mutating permissions inside it.

(deftest source-tables-readable?-card-tag-test
  (testing "a Card a query source names is authorized in its own right"
    (mt/with-temp [:model/Collection collection {}
                   :model/Card {card-id :id} {:collection_id (:id collection)
                                              :dataset_query (mt/mbql-query venues)}]
      (mt/with-non-admin-groups-no-collection-perms collection
        (let [transform {:name "t" :target {:type "table" :name "t"} :source (native-source (mt/id)
                                                                                            (format "SELECT * FROM {{#%d}} AS c" card-id)
                                                                                            [(card-tag card-id)])}]
          (mt/with-user-in-groups [group {:name "transforms"}
                                   user  [group]]
            (mt/with-data-analyst-role! (:id user)
              (mt/with-no-data-perms-for-all-users!
                (mt/with-db-perm-for-group! group (mt/id) :perms/view-data :unrestricted
                  (mt/with-db-perm-for-group! group (mt/id) :perms/create-queries :query-builder-and-native
                    (testing "refused while the Card's collection is unreadable"
                      (mt/with-current-user (:id user)
                        (is (false? (transforms.u/source-tables-readable? transform)))))
                    (perms/grant-collection-read-permissions! group collection)
                    (testing "allowed once the Card is readable"
                      (mt/with-current-user (:id user)
                        (is (true? (transforms.u/source-tables-readable? transform)))))))))))))))

(deftest source-tables-readable?-table-tag-test
  (testing "a `{{table}}` tag is authorized against that Table, so a per-table permission still applies"
    (let [table-id  (mt/id :users)
          transform {:name "t" :target {:type "table" :name "t"} :source (native-source (mt/id) "SELECT * FROM {{users}}" [(table-tag "users" table-id)])}]
      (mt/with-user-in-groups [group {:name "transforms"}
                               user  [group]]
        (mt/with-data-analyst-role! (:id user)
          (mt/with-no-data-perms-for-all-users!
            (mt/with-db-perm-for-group! group (mt/id) :perms/view-data :unrestricted
              (mt/with-db-perm-for-group! group (mt/id) :perms/create-queries :query-builder-and-native
                (testing "allowed while the tagged Table is queryable"
                  (mt/with-current-user (:id user)
                    (is (true? (transforms.u/source-tables-readable? transform)))))
                (data-perms/set-table-permission! (:id group) table-id :perms/view-data :blocked)
                (testing "refused once the tagged Table is blocked"
                  (mt/with-current-user (:id user)
                    (is (false? (transforms.u/source-tables-readable? transform)))))))))))))

(deftest source-tables-readable?-mbql-source-table-test
  (testing "the Tables an MBQL source reads are authorized, whether named by the query or reached through a join"
    (let [users     (mt/id :users)
          venues    (mt/id :venues)
          cats      (mt/id :categories)
          mp        (mt/metadata-provider)
          plain     {:name "t" :target {:type "table" :name "t"} :source {:type  :query
                                                                          :query (lib/query mp (lib.metadata/table mp users))}}
          joined    {:name "t" :target {:type "table" :name "t"} :source {:type  :query
                                                                          :query (-> (lib/query mp (lib.metadata/table mp venues))
                                                                                     (lib/join (lib/join-clause
                                                                                                (lib.metadata/table mp cats)
                                                                                                [(lib/= (lib.metadata/field mp (mt/id :venues :category_id))
                                                                                                        (lib.metadata/field mp (mt/id :categories :id)))])))}}]
      (mt/with-user-in-groups [group {:name "transforms"}
                               user  [group]]
        (mt/with-no-data-perms-for-all-users!
          (mt/with-db-perm-for-group! group (mt/id) :perms/view-data :unrestricted
            (mt/with-db-perm-for-group! group (mt/id) :perms/create-queries :query-builder
              (testing "allowed while every Table the query reads is queryable"
                (mt/with-current-user (:id user)
                  (is (true? (transforms.u/source-tables-readable? plain)))
                  (is (true? (transforms.u/source-tables-readable? joined)))))
              (data-perms/set-table-permission! (:id group) users :perms/view-data :blocked)
              (data-perms/set-table-permission! (:id group) cats :perms/view-data :blocked)
              (testing "refused once the Table the query names is blocked"
                (mt/with-current-user (:id user)
                  (is (false? (transforms.u/source-tables-readable? plain)))))
              (testing "refused once a joined Table is blocked, though the Table it starts from is not"
                (mt/with-current-user (:id user)
                  (is (false? (transforms.u/source-tables-readable? joined))))))))))))

(deftest source-query-permissions-check-requires-user-test
  (testing "the source query permission check refuses to run without a bound user"
    (let [transform {:name "t" :target {:type "table" :name "t"} :source (native-source (mt/id) "SELECT 1" [])}]
      (binding [api/*current-user-id* nil]
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"needs to be run with a bound user"
                              (transforms.u/check-source-query-permissions! transform)))))))

(deftest activate-table-and-mark-computed-sets-is-writable-false-test
  (testing "activate-table-and-mark-computed! sets is_writable to false on computed transform tables"
    (let [target {:type "table" :schema nil :name "test_computed_writable"}
          synced-table (atom nil)]
      (mt/with-temp [:model/Database db {:engine :h2}]
        ;; Mock sync-table! to just create the table in Metabase without needing a real DB table
        (with-redefs [sync/create-table! (fn [database table-map]
                                           (let [created (t2/insert-returning-instance!
                                                          :model/Table
                                                          {:db_id          (:id database)
                                                           :name           (:name table-map)
                                                           :schema         (:schema table-map)
                                                           :active         true
                                                           :is_writable    (:is_writable table-map)
                                                           :data_source    (:data_source table-map)
                                                           :data_authority (:data_authority table-map)})]
                                             (reset! synced-table created)
                                             created))
                      sync/sync-table!     (constantly nil)
                      driver/table-exists? (constantly false)]
          (transforms-base.u/activate-table-and-mark-computed! (driver.u/lib-database (:id db)) target)
          (is (some? @synced-table))
          (let [table (t2/select-one :model/Table :id (:id @synced-table))]
            (is (= :computed (:data_authority table)))
            (is (false? (:is_writable table))
                "Computed transform tables should have is_writable=false")))))))

(deftest target-table-handles-nil-schema-test
  (testing "target-table can find a Table row with schema=nil (GDGT-2144)"
    (mt/with-temp [:model/Database {db-id :id} {:engine :h2}
                   :model/Table _table {:db_id  db-id
                                        :schema nil
                                        :name   "some_nil_schema_table"
                                        :active true}]
      (let [found (transforms-base.u/target-table db-id {:type "table" :schema nil :name "some_nil_schema_table"})]
        (is (some? found)
            "target-table must find a Table row with schema=nil — otherwise schemas-less drivers (MySQL) would silently miss their targets")
        (is (= "some_nil_schema_table" (:name found)))))))

(deftest transform-hydration-test
  (testing "hydrating :transform on a table"
    (mt/with-premium-features #{:transforms-basic}
      (let [target {:type "table" :schema nil :name "hydration_test_table"}]
        (mt/with-temp [:model/Table table {}
                       :model/Transform {transform-id :id} {:target          target
                                                            :name            "Test Hydration Transform"
                                                            :target_table_id (:id table)}]
          (let [hydrated (t2/hydrate table :transform)]
            (is (some? (:transform hydrated)))
            (is (= transform-id (-> hydrated :transform :id))))))))
  (testing "hydrating :transform returns nil when no transform targets the table"
    (mt/with-premium-features #{:transforms-basic}
      (mt/with-temp [:model/Table table {}]
        (let [hydrated (t2/hydrate table :transform)]
          (is (nil? (:transform hydrated))))))))

(deftest transform-pool-uses-its-own-leak-detector-test
  (testing "Inside a `with-transform-connection` scope, the data-warehouse pool's
            `unreturnedConnectionTimeout` default tracks the transform's bound `*query-timeout-ms*` — not the
            ambient `MB_DB_QUERY_TIMEOUT_MINUTES`. This is what makes transforms safe without weakening the leak
            detector on the default pool: the `:transform` pool is created with a different value (transform-timeout)
            than the `:default` pool (db-query-timeout)."
    (mt/with-temporary-setting-values [jdbc-data-warehouse-unreturned-connection-timeout-seconds nil]
      (binding [driver.settings/*query-timeout-ms* (u/minutes->ms 20)]
        (testing "outside `with-transform-connection`, the default is db-query-timeout in seconds"
          (is (= (* 20 60)
                 (driver.settings/jdbc-data-warehouse-unreturned-connection-timeout-seconds))))
        (testing "inside `with-transform-connection` with the transform rebinding *query-timeout-ms*, the default
                  rises to transform-timeout in seconds — so the `:transform` pool created in this scope picks up
                  the longer leak-detector"
          (driver.conn/with-transform-connection
            (binding [driver.settings/*query-timeout-ms* (u/minutes->ms 240)]
              (is (= (* 240 60)
                     (driver.settings/jdbc-data-warehouse-unreturned-connection-timeout-seconds))))))
        (testing "an explicit env-var/setting override still wins over the computed default"
          (mt/with-temporary-setting-values [jdbc-data-warehouse-unreturned-connection-timeout-seconds 15]
            (driver.conn/with-transform-connection
              (binding [driver.settings/*query-timeout-ms* (u/minutes->ms 240)]
                (is (= 15 (driver.settings/jdbc-data-warehouse-unreturned-connection-timeout-seconds)))))))))))

(deftest transform-connection-type-is-distinct-pool-key-test
  (testing "The pool cache key derived from `*connection-type*` distinguishes `:transform` from `:default`, so the
            two contexts get separate c3p0 pools with separate properties. This is the core mechanism that keeps the
            default pool's leak detector tight on non-transform instances."
    (mt/with-temp [:model/Database db {:engine :h2}]
      (is (= :default
             (driver.conn/connection-pool-type db)))
      (driver.conn/with-transform-connection
        (is (= :transform
               (driver.conn/connection-pool-type db)))))))

;; Not ^:parallel: the kondo linter flags `set-statement-query-timeout!` (`!`-suffixed, so classified "destructive")
;; when used inside a parallel test. The call site here only mutates a local proxy Statement and is safe, but marking
;; synchronous avoids growing the whitelist.
(deftest set-statement-query-timeout!-test
  (testing "the helper that populates Statement.setQueryTimeout reads *query-timeout-ms* and converts to seconds.
            Proved via a mock Statement so the test is deterministic and independent of any driver's enforcement
            semantics."
    (let [captured-seconds (atom nil)
          ;; `set-query-timeout!` reads the Statement's Connection to decide whether the driver would
          ;; send MariaDB-only syntax; an unimplemented `getConnection` would throw before the timeout
          ;; is ever set. A nil Connection makes that check fall through to "timeouts work".
          mock-stmt        (proxy [java.sql.Statement] []
                             (getConnection [] nil)
                             (setQueryTimeout [secs] (reset! captured-seconds secs)))
          set-timeout!     @#'sql-jdbc.execute/set-statement-query-timeout!]
      (testing "default dynamic scope"
        (binding [driver.settings/*query-timeout-ms* (u/minutes->ms 3)]
          (set-timeout! :h2 mock-stmt)
          (is (= (* 3 60) @captured-seconds))))
      (testing "transform-scope rebinding lands in the Statement"
        (binding [driver.settings/*query-timeout-ms* (u/minutes->ms 90)]
          (set-timeout! :h2 mock-stmt)
          (is (= (* 90 60) @captured-seconds))))
      (testing "a throwing driver does not propagate the exception"
        (let [throwing-stmt (proxy [java.sql.Statement] []
                              (getConnection [] nil)
                              (setQueryTimeout [_] (throw (java.sql.SQLFeatureNotSupportedException.))))]
          (is (nil? (set-timeout! :h2 throwing-stmt)))))
      (testing "drivers that opt out via :jdbc/set-query-timeout=false skip the call entirely"
        (reset! captured-seconds :not-called)
        (with-redefs [driver/database-supports? (fn [_ feature _] (not= feature :jdbc/set-query-timeout))]
          (binding [driver.settings/*query-timeout-ms* (u/minutes->ms 3)]
            (set-timeout! :sparksql mock-stmt)
            (is (= :not-called @captured-seconds))))))))

(deftest run-cancelable-transform!-propagates-timeout-to-driver-test
  (testing "run-cancelable-transform! rebinds *query-timeout-ms* for the whole transform body, so any driver that
            reads the dynamic var at query time (SQL JDBC via setQueryTimeout, Mongo/Druid/BigQuery directly) sees
            the transform timeout instead of db-query-timeout."
    (let [driver-observed-timeout-ms (atom nil)]
      (with-redefs [driver/schema-exists?                            (constantly true)
                    driver/create-schema-if-needed!                  (constantly nil)
                    transforms-base.u/get-source-range-params        (constantly nil)
                    transforms-base.u/save-run-checkpoint-range!     (constantly nil)
                    transforms-base.u/save-watermark!                (constantly nil)
                    transforms.canceling/chan-start-timeout-vthread! (constantly nil)
                    transforms.canceling/chan-start-run!             (constantly nil)
                    transforms.canceling/chan-end-run!               (constantly nil)
                    transform-run/succeed-started-run!               (constantly nil)]
        (mt/with-premium-features #{:transforms-basic}
          (mt/with-temporary-setting-values [transform-timeout 90]
            (transforms.u/run-cancelable-transform!
             1 (merge base-transform {:id 1 :target {:type "table" :name "t"}}) :h2 {:db-id 1 :conn-spec {} :output-schema "x"}
             (fn [_cancel-chan _range-params]
               (reset! driver-observed-timeout-ms driver.settings/*query-timeout-ms*)
               {:status :succeeded})))))
      (is (= (u/minutes->ms 90) @driver-observed-timeout-ms)))))

;;; -------------------------------------------------- `:metabase-transforms/incremental-rows` --------------------------------------------------

(defn- run-cancelable-with-mocks!
  "Drive `run-cancelable-transform!` with stubbed lifecycle (schema, checkpoint, watermark, canceling) and wrap `driver-result` in the production `{:status :succeeded :result …}` envelope."
  ([transform source-range-params driver-result]
   (run-cancelable-with-mocks! transform source-range-params driver-result :h2))
  ([transform source-range-params driver-result driver]
   (with-redefs [driver/schema-exists?                            (constantly true)
                 driver/create-schema-if-needed!                  (constantly nil)
                 transforms-base.u/get-source-range-params        (constantly source-range-params)
                 transforms-base.u/save-run-checkpoint-range!     (constantly nil)
                 transforms-base.u/save-watermark!                (constantly nil)
                 transforms.canceling/chan-start-timeout-vthread! (constantly nil)
                 transforms.canceling/chan-start-run!             (constantly nil)
                 transforms.canceling/chan-end-run!               (constantly nil)
                 transform-run/succeed-started-run!               (constantly nil)]
     (mt/with-premium-features #{:transforms-basic}
       (transforms.u/run-cancelable-transform!
        1 transform driver {:db-id 1 :conn-spec {} :output-schema "x"}
        (fn [_cancel-chan _range-params]
          {:status :succeeded :result driver-result}))))))

(deftest run-cancelable-transform!-emits-incremental-rows-test
  (mt/with-prometheus-system! [_ system]
    (testing "Non-incremental transform: `get-source-range-params` returns nil → no emission, both branches stay at zero"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (run-cancelable-with-mocks!
       (merge base-transform {:id 1 :target {:type "table" :name "t"}})
       nil
       {:rows-affected 100})
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "true"}))))
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "true"}))))
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"})))))
    (testing "First incremental run (no watermark) → {full-incremental-run=true}, both types bumped from the same scan"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (run-cancelable-with-mocks!
       (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value nil})
       {:column source-column :checkpoint-filter-field-id 42 :rows-available 1000}
       {:rows-affected 1000})
      (is (== 1 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "true"}))))
      (is (== 1 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "true"}))))
      (is (== 1000 (:sum (mt/metric-value system :metabase-transforms/incremental-rows
                                          {:type "available" :full-incremental-run "true"}))))
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"})))))
    (testing "Subsequent incremental run (watermark present) → {full-incremental-run=false}, attrition surfaces as sum mismatch"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (run-cancelable-with-mocks!
       (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value "42"})
       {:column source-column :checkpoint-filter-field-id 42 :rows-available 500}
       {:rows-affected 120})
      (is (== 1 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 1 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"}))))
      (is (== 500 (:sum (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 120 (:sum (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"})))))
    (testing "Driver result missing :rows-affected (defensive contract) → no emission on either side"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (run-cancelable-with-mocks!
       (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value "42"})
       {:column source-column :checkpoint-filter-field-id 42 :rows-available 999}
       {:some-other-shape "no rows-affected here"})
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"})))))
    (testing "Python-shaped driver result (clj-http response augmented with :rows-affected by run-python-transform-impl!) emits the metric"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (run-cancelable-with-mocks!
       (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value "42"})
       {:column source-column :checkpoint-filter-field-id 42 :rows-available 800}
       {:status 200 :body {:exit_code 0} :rows-affected 750})
      (is (== 1 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 1 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"}))))
      (is (== 800 (:sum (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 750 (:sum (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"})))))
    (testing "Incremental run whose source-range-params lacks :rows-available → no emission on either side"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (run-cancelable-with-mocks!
       (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value "42"})
       {:column source-column :checkpoint-filter-field-id 42}
       {:rows-affected 100})
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "available" :full-incremental-run "false"}))))
      (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                         {:type "processed" :full-incremental-run "false"})))))
    (testing "Unreliable driver (`:transforms/accurate-rows-affected` false) on the CTAS path emits nothing — neither rows-available nor rows-processed, since the driver's full-rebuild count is untrustworthy"
      (defmethod driver/database-supports? [:h2 :transforms/accurate-rows-affected] [_ _ _] false)
      (try
        (analytics/clear! :metabase-transforms/incremental-rows)
        (run-cancelable-with-mocks!
         (merge base-transform {:id 1 :target {:type "table-incremental" :schema "x" :name "tgt"} :last_checkpoint_value nil})
         {:column source-column :checkpoint-filter-field-id 42 :rows-available 1000}
         {:rows-affected 0})
        (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                           {:type "available" :full-incremental-run "true"})))
            "rows-available is suppressed for an unreliable driver's full-rebuild run")
        (is (== 0 (:count (mt/metric-value system :metabase-transforms/incremental-rows
                                           {:type "processed" :full-incremental-run "true"})))
            "rows-processed is suppressed — the driver's full-rebuild count is untrustworthy")
        (finally
          (remove-method driver/database-supports? [:h2 :transforms/accurate-rows-affected]))))
    (testing "Unreliable driver on the INSERT path still emits the driver count (rows-affected is accurate on the cumulative-target INSERT path even when CTAS counts are not)"
      (defmethod driver/database-supports? [:h2 :transforms/accurate-rows-affected] [_ _ _] false)
      (try
        (analytics/clear! :metabase-transforms/incremental-rows)
        (run-cancelable-with-mocks!
         (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value "42"})
         {:column source-column :checkpoint-filter-field-id 42 :rows-available 500}
         {:rows-affected 120})
        (is (== 120 (:sum (mt/metric-value system :metabase-transforms/incremental-rows
                                           {:type "processed" :full-incremental-run "false"})))
            "INSERT path records the driver's count (120); it stays accurate on unreliable-CTAS drivers")
        (finally
          (remove-method driver/database-supports? [:h2 :transforms/accurate-rows-affected]))))
    (testing "A throw from the emission helper must NOT escape into the outer try/catch — the run already succeeded"
      (analytics/clear! :metabase-transforms/incremental-rows)
      (mt/with-dynamic-fn-redefs [transforms.instrumentation/record-incremental-rows!
                                  (fn [& _] (throw (ex-info "Synthetic emission failure" {})))]
        (is (= {:status :succeeded :result {:rows-affected 1000}}
               (run-cancelable-with-mocks!
                (merge base-transform {:id 1 :target {:type "table-incremental" :name "t"} :last_checkpoint_value nil})
                {:column source-column :checkpoint-filter-field-id 42 :rows-available 1000}
                {:rows-affected 1000}))
            "run-cancelable-transform! returns the success envelope; the emission throw is swallowed.")))))

(deftest ^:parallel massage-sql-query-test
  (testing "massage-sql-query sets disable-remaps? and disable-max-results?"
    (let [query    (lib/query (mt/metadata-provider) (lib.metadata/table (mt/metadata-provider) (mt/id :orders)))
          massaged (transforms-base.u/massage-sql-query query)]
      (is (true? (get-in massaged [:middleware :disable-remaps?])))
      (is (true? (get-in massaged [:middleware :disable-max-results?]))))))

(deftest activate-table-resolves-nil-schema-test
  (testing "activate-table-and-mark-computed! resolves nil schema when physical table exists in default schema"
    (let [target {:type "table" :schema nil :name "test_nil_schema_fix"}
          synced-table (atom nil)]
      (mt/with-temp [:model/Database db {:engine :h2, :default_schema "PUBLIC"}]
        (with-redefs [sync/create-table! (fn [database table-map]
                                           (let [created (t2/insert-returning-instance!
                                                          :model/Table
                                                          {:db_id          (:id database)
                                                           :name           (:name table-map)
                                                           :schema         (:schema table-map)
                                                           :active         true
                                                           :is_writable    (:is_writable table-map)
                                                           :data_source    (:data_source table-map)
                                                           :data_authority (:data_authority table-map)})]
                                             (reset! synced-table created)
                                             created))
                      sync/sync-table!   (constantly nil)
                      ;; Simulate: physical table exists in "PUBLIC" (H2's default schema)
                      driver/table-exists? (fn [_driver _db table]
                                             (= "PUBLIC" (:schema table)))]
          (transforms-base.u/activate-table-and-mark-computed! (driver.u/lib-database (:id db)) target)
          (is (some? @synced-table))
          (let [table (t2/select-one :model/Table :id (:id @synced-table))]
            (is (= "PUBLIC" (:schema table))
                "Table schema should be updated to the driver's default schema"))))))
  (testing "activate-table-and-mark-computed! leaves nil schema when physical table has no default schema"
    (let [target {:type "table" :schema nil :name "test_nil_schema_no_default"}
          synced-table (atom nil)]
      (mt/with-temp [:model/Database db {:engine :h2}]
        (with-redefs [sync/create-table! (fn [database table-map]
                                           (let [created (t2/insert-returning-instance!
                                                          :model/Table
                                                          {:db_id          (:id database)
                                                           :name           (:name table-map)
                                                           :schema         (:schema table-map)
                                                           :active         true
                                                           :is_writable    (:is_writable table-map)
                                                           :data_source    (:data_source table-map)
                                                           :data_authority (:data_authority table-map)})]
                                             (reset! synced-table created)
                                             created))
                      sync/sync-table!   (constantly nil)
                      ;; Simulate: physical table does NOT exist under default schema
                      driver/table-exists? (constantly false)]
          (transforms-base.u/activate-table-and-mark-computed! (driver.u/lib-database (:id db)) target)
          (is (some? @synced-table))
          (let [table (t2/select-one :model/Table :id (:id @synced-table))]
            (is (nil? (:schema table))
                "Table schema should remain nil when physical table isn't in default schema")))))))

(defn- matrix-row
  [i db-id query]
  {:name   (str "readability matrix " i)
   :source {:type :query :query query}
   :target {:type "table" :name (str "readability_matrix_" i) :database db-id}})

(defn- per-query-permissions
  "The delays of [[transforms.u/prefetch-source-models]] for `transforms`, each answered by the check of its own query."
  [transforms]
  (into {}
        (map (fn [transform]
               (let [query (get-in transform [:source :query])]
                 [(#'transforms.u/source-query-key query)
                  (delay (#'transforms.u/source-query-permissions-ok? query))])))
        transforms))

(deftest source-readability-of-list-equals-answer-of-each-query-test
  (testing "a list of transforms gets the readability and permissions that checking each source query on its own gives"
    (mt/with-premium-features #{:transforms-basic :hosting :advanced-permissions}
      (mt/with-temp [:model/Database           {b-id :id}       {:engine :h2}
                     :model/Collection         collection       {}
                     :model/Card               {card-id :id}    {:collection_id (:id collection)
                                                                 :dataset_query (lib/query (mt/metadata-provider)
                                                                                           (lib.metadata/table (mt/metadata-provider) (mt/id :venues)))}
                     :model/NativeQuerySnippet {snippet-id :id} {:name "readability matrix snippet" :content "1"}]
        (mt/with-non-admin-groups-no-collection-perms collection
          (mt/with-user-in-groups [native-group {:name "readability native"}
                                   native-user  [native-group]]
            (mt/with-user-in-groups [builder-group {:name "readability builder"}
                                     builder-user  [builder-group]]
              (mt/with-user-in-groups [b-group {:name "readability database b"}
                                       b-user  [b-group]]
                (perms/grant-collection-read-permissions! native-group collection)
                (mt/with-model-cleanup [:model/Transform]
                  (mt/with-no-data-perms-for-all-users!
                    (mt/with-db-perms-for-group! native-group (mt/id) {:perms/view-data      :unrestricted
                                                                       :perms/create-queries :query-builder-and-native
                                                                       :perms/transforms     :yes}
                      (mt/with-db-perms-for-group! builder-group (mt/id) {:perms/view-data      :unrestricted
                                                                          :perms/create-queries :query-builder}
                        (mt/with-db-perms-for-group! b-group b-id {:perms/view-data      :unrestricted
                                                                   :perms/create-queries :query-builder-and-native
                                                                   :perms/transforms     :yes}
                          (let [mp-a     (lib-be/application-database-metadata-provider (mt/id))
                                mp-b     (lib-be/application-database-metadata-provider b-id)
                                tag      (fn [tag-name tag-type extra]
                                           {tag-name (merge {:id tag-name :name tag-name :display-name tag-name :type tag-type} extra)})
                                native   (fn [mp sql tags]
                                           (cond-> (lib/native-query mp sql)
                                             tags (lib/with-template-tags tags)))
                                queries  [[(mt/id) (native mp-a "SELECT 1 AS a" nil)]
                                          [(mt/id) (native mp-a "SELECT 2 AS a" nil)]
                                          [(mt/id) (native mp-a "SELECT {{x}} AS a" (tag "x" :text {}))]
                                          [(mt/id) (native mp-a "SELECT {{snippet: readability matrix snippet}} AS a"
                                                           (tag "snippet: readability matrix snippet" :snippet
                                                                {:snippet-name "readability matrix snippet" :snippet-id snippet-id}))]
                                          [(mt/id) (native mp-a (str "SELECT * FROM {{#" card-id "}} AS c")
                                                           (tag (str "#" card-id) :card {:card-id card-id}))]
                                          [(mt/id) (lib/query mp-a (lib.metadata/table mp-a (mt/id :venues)))]
                                          [b-id (native mp-b "SELECT 1 AS a" nil)]
                                          [b-id (native mp-b "SELECT 2 AS a" nil)]]
                                ids      (mt/with-current-user (mt/user->id :crowberto)
                                           (mapv :id (transform/create-transforms!
                                                      (vec (map-indexed (fn [i [db-id query]] (matrix-row i db-id query)) queries)))))
                                expected (fn [transforms]
                                           (let [cache (assoc (transforms.u/prefetch-source-models transforms)
                                                              :source-query-permissions (per-query-permissions transforms))]
                                             {:source_readable (mapv #(transforms.u/source-tables-readable? (transforms.u/->definition %)) transforms)
                                              :permissions     (mapv #(select-keys % [:can_read :can_write])
                                                                     (transform/assoc-permissions transforms cache [:can_read :can_write]))}))
                                actual   (fn [transforms]
                                           {:source_readable (mapv :source_readable (transforms.u/add-source-readable transforms))
                                            :permissions     (mapv #(select-keys % [:can_read :can_write])
                                                                   (t2/hydrate transforms :can_read :can_write))})]
                            (doseq [[label user-id] [["a superuser" (mt/user->id :crowberto)]
                                                     ["an analyst with native access to the first database" (:id native-user)]
                                                     ["an analyst with query builder access to the first database" (:id builder-user)]
                                                     ["an analyst with native access to the second database" (:id b-user)]]]
                              (mt/with-data-analyst-role! user-id
                                (mt/with-current-user user-id
                                  (let [transforms (t2/select :model/Transform :id [:in ids] {:order-by [:id]})]
                                    (testing label
                                      (is (= (expected transforms) (actual transforms))))))))
                            (testing "the matrix tells readable and unreadable sources apart"
                              (mt/with-data-analyst-role! (:id native-user)
                                (mt/with-current-user (:id native-user)
                                  (let [transforms (t2/select :model/Transform :id [:in ids] {:order-by [:id]})]
                                    (is (= [true true true true true true false false]
                                           (:source_readable (actual transforms))))))))
                            (testing "the matrix tells native and query builder access apart, a source that cannot be preprocessed for lack of a value counting as readable"
                              (mt/with-data-analyst-role! (:id builder-user)
                                (mt/with-current-user (:id builder-user)
                                  (let [transforms (t2/select :model/Transform :id [:in ids] {:order-by [:id]})]
                                    (is (= [false false true false false true false false]
                                           (:source_readable (actual transforms))))))))))))))))))))))
