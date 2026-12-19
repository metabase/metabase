(ns metabase.sync.fetch-metadata-test
  (:require
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.sync-metadata :as sync-metadata]
   [metabase.sync.sync-metadata.fks :as sync-fks]
   [metabase.sync.util-test :as sync.util-test]
   [metabase.test :as mt]
   [metabase.tracing.core :as tracing]
   [metabase.tracing.test-util :as tracing.tu]
   [metabase.workspaces.table-remapping :as ws.table-remapping]
   [toucan2.core :as t2])
  (:import
   (com.mchange.v2.resourcepool CannotAcquireResourceException)
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(defn- tables-attempted
  "Run the describe-table fallback over the test DB with every table failing with `e`. Returns the number of tables
  attempted and whether the run threw."
  [e]
  (let [attempted (atom 0)
        ;; outside the redef: the first `mt/db` creates and syncs the test DB, which must not see the failures
        db        (lib.metadata/database (mt/metadata-provider))]
    (mt/with-dynamic-fn-redefs [fetch-metadata/table-fields-metadata (fn [_database _table _remap-table]
                                                                       (swap! attempted inc)
                                                                       (throw e))]
      (let [threw? (try
                     (dorun (#'fetch-metadata/describe-fields-using-describe-table :h2 db))
                     false
                     (catch Throwable _ true))]
        {:attempted @attempted, :threw? threw?}))))

(deftest describe-fields-fallback-aborts-on-transient-failure-test
  (testing "an unreachable warehouse fails every table the same way, so stop after the first (GHY-4944)"
    (is (= {:attempted 1, :threw? true}
           (tables-attempted (SQLException. "Connections could not be acquired from the underlying database!"
                                            (CannotAcquireResourceException. "A ResourcePool could not acquire a resource"))))))
  (testing "a failure specific to one table is skipped, and the rest are still described"
    (is (=? {:attempted #(> % 1), :threw? false}
            (tables-attempted (SQLException. "permission denied for table"))))))

(defn- sql-exception
  ([message state] (sql-exception message state 0))
  ([message state code] (SQLException. ^String message ^String state (int code))))

(deftest log-if-error-levels-test
  (testing "the sync step logs every failure; fetch-metadata adds an ERROR only for what might be a Metabase bug (GHY-4946)"
    (doseq [[expected e] [[:error (SQLException. "syntax error at or near \"FROM\"" "42601")]
                          [:debug (ex-info "Unable to connect to the database" {} (CannotAcquireResourceException. "x"))]
                          [:debug (sql-exception "password authentication failed for user \"mb\"" "28P01")]
                          [:debug (sql-exception "permission denied for table orders" "42501")]
                          [:debug (sql-exception "SELECT command denied to user 'mb'@'localhost' for table 'orders'" "42000" 1142)]
                          [:error (sql-exception "You have an error in your SQL syntax" "42000" 1064)]
                          [:debug (ex-info "Error executing query" {} (sql-exception "ERROR: user mapping not found for \"mb\"" "42704"))]
                          [:debug (RuntimeException. "You are not authorized to perform: athena:ListDatabases on the resource.")]
                          [:debug (sql-exception "User: arn:aws:iam::1:user/mb is not authorized to perform: glue:GetTables" "HY000")]]]
      (testing (ex-message e)
        (is (= [expected]
               ;; `log-if-error` is a macro, so it logs under the namespace it's expanded in
               (mt/with-log-messages-for-level [messages [metabase.sync.fetch-metadata-test :debug]]
                 (is (thrown? Throwable (fetch-metadata/log-if-error "test" (throw e))))
                 (mapv :level (messages)))))))))

(defn- include-nested-fields!
  "Call [[fetch-metadata/include-nested-fields-for-table]] for `fields` of the venues table, with a driver that supports
  `:nested-field-columns` when `supported?`, a search that finds one nested field, and `remap-table`. Returns the
  fields and the names of the tables the search ran for."
  [fields supported? remap-table]
  (let [searched (atom [])
        nested   {:name "doc → a", :database-type "text", :base-type :type/Text, :database-position 0
                  :nfc-path [:doc :a]}
        db       (lib.metadata/database meta/metadata-provider)
        table    (lib.metadata/table meta/metadata-provider (meta/id :venues))]
    (mt/with-dynamic-fn-redefs [driver.u/supports? (fn [_driver feature _db]
                                                     (and supported? (= feature :nested-field-columns)))]
      ;; `describe-nested-field-columns` is a multimethod, which `mt/with-dynamic-fn-redefs` cannot replace
      (with-redefs [sql-jdbc.sync/describe-nested-field-columns (fn [_driver _db table]
                                                                  (swap! searched conj (:name table))
                                                                  #{nested})]
        {:fields   (fetch-metadata/include-nested-fields-for-table fields db table remap-table)
         :searched @searched
         :nested   nested}))))

(deftest include-nested-fields-for-table-skips-tables-without-json-test
  (testing "the search for nested field columns runs only for a table that has a JSON column"
    (let [id-field  {:name "id", :database-type "int", :base-type :type/Integer, :database-position 0}
          ;; a subtype of `:type/JSON`, so that only `isa?` and not `=` finds it
          doc       {:name "doc", :database-type "json", :base-type :type/DruidJSON, :database-position 1}
          remap     (constantly {:schema "ISO", :name "VENUES_COPY"})
          throwing  (fn [_from-spec] (throw (ex-info "the remap read failed" {})))]
      (testing "no JSON column: no search, no remap, and the fields are returned as they are"
        (is (= {:fields #{id-field}, :searched []}
               (dissoc (include-nested-fields! #{id-field} true throwing) :nested))))
      (testing "a JSON column on a driver without `:nested-field-columns`: no search"
        (is (= {:fields #{id-field doc}, :searched []}
               (dissoc (include-nested-fields! #{id-field doc} false throwing) :nested))))
      (testing "a JSON column: the search runs at the remapped location and its fields are added"
        (let [{:keys [fields searched nested]} (include-nested-fields! #{id-field doc} true remap)]
          (is (= #{id-field doc nested} fields))
          (is (= ["VENUES_COPY"] searched)))))))

(deftest index-metadata-reads-the-remapped-table-test
  (testing "index-metadata asks the driver for the indexes of the table that remap-table gives"
    (mt/test-driver :h2
      (let [database (lib.metadata/database (mt/metadata-provider))
            table    (t2/select-one :model/Table :id (mt/id :venues))
            asked    (atom [])]
        ;; `describe-table-indexes` is a multimethod, which `mt/with-dynamic-fn-redefs` cannot replace
        (with-redefs [driver/describe-table-indexes (fn [_driver _database t]
                                                      (swap! asked conj (select-keys t [:schema :name]))
                                                      #{})]
          (testing "without a remap, the table itself"
            (fetch-metadata/index-metadata database table (constantly nil))
            (is (= [{:schema "PUBLIC" :name "VENUES"}] @asked)))
          (reset! asked [])
          (testing "with a remap, the workspace copy"
            (fetch-metadata/index-metadata database table (constantly {:schema "ISO" :name "VENUES_COPY"}))
            (is (= [{:schema "ISO" :name "VENUES_COPY"}] @asked))))))))

(deftest nested-field-search-count-skips-tables-without-json-test
  (testing "a table with no JSON column is neither searched for nested field columns nor counted as searched"
    (mt/test-driver :h2
      (let [db       (mt/db)
            searched (atom 0)]
        (mt/with-dynamic-fn-redefs [driver.u/supports? (fn [_driver feature _db]
                                                         (= feature :nested-field-columns))]
          ;; `describe-nested-field-columns` is a multimethod, which `mt/with-dynamic-fn-redefs` cannot replace
          (with-redefs [sql-jdbc.sync/describe-nested-field-columns (fn [_driver _db _table]
                                                                      (swap! searched inc)
                                                                      #{})]
            (let [step-info (:step-info (sync.util-test/sync-database! "sync-fields" db))]
              (is (zero? @searched))
              (is (nil? (:nested-field-tables step-info))))))))))

(deftest catalog-reads-are-traced-test
  (testing "the catalog reads of sync are spans of their own, so a trace shows their time"
    (tracing.tu/with-span-exporter [exporter]
      (try
        (tracing/init-enabled-groups! "sync" "INFO")
        (let [database (driver.u/lib-database (mt/id))
              table    (t2/select-one :model/Table :id (mt/id :venues))]
          (fetch-metadata/db-metadata database)
          (fetch-metadata/table-fields-metadata database table (fetch-metadata/table-remapper database))
          ;; no span for `describe-database`: its table list can be a reducible that is read later
          (is (= #{"sync.catalog.describe-table-fields"}
                 (into #{} (map :name) (tracing.tu/finished-spans exporter)))))
        (finally
          (tracing/shutdown-groups!))))))

(deftest catalog-reads-are-prometheus-metrics-test
  (testing "the catalog reads of sync are Prometheus metrics, by driver and read"
    ;; outside the system, so that the sync that creates the test database is not counted
    (let [database (driver.u/lib-database (mt/id))
          table    (t2/select-one :model/Table :id (mt/id :venues))]
      (mt/with-prometheus-system! [_ system]
        (fetch-metadata/table-fields-metadata database table (fetch-metadata/table-remapper database))
        (fetch-metadata/table-fields-metadata database table (fetch-metadata/table-remapper database))
        (let [labels {:driver "h2" :read "describe-table-fields"}]
          (is (= 2.0 (mt/metric-value system :metabase-sync/catalog-reads labels)))
          (testing "the time of the reads is a total in a counter, not a histogram"
            (is (number? (mt/metric-value system :metabase-sync/catalog-read-ms labels)))
            (is (nil? (mt/metric-value system :metabase-sync/catalog-read-duration-ms labels)))))))))

(deftest describe-database-is-not-a-catalog-read-metric-test
  (testing "the table list can be a reducible that the sync-tables step reads while it writes, so it has no metric of its own"
    (let [database (driver.u/lib-database (mt/id))]
      (mt/with-prometheus-system! [_ system]
        (fetch-metadata/db-metadata database)
        (is (zero? (or (mt/metric-value system :metabase-sync/catalog-reads {:driver "h2" :read "describe-database"}) 0)))))))

(deftest nested-field-search-count-is-tables-searched-test
  (testing "the count of tables searched for nested field columns leaves out the tables that the search skips"
    (let [searched (atom 0)]
      ;; `with-redefs` and not `mt/with-dynamic-fn-redefs`: `describe-nested-field-columns` is a multimethod
      (with-redefs [fetch-metadata/searches-nested-fields?      (fn [_database fields]
                                                                  (boolean (some #(= "LATITUDE" (:name %)) fields)))
                    sql-jdbc.sync/describe-nested-field-columns (fn [_driver _database _table]
                                                                  (swap! searched inc)
                                                                  #{})]
        (let [step-info (:step-info (sync.util-test/sync-database! "sync-fields" (mt/db)))]
          (is (pos? @searched))
          (is (= @searched (:nested-field-tables step-info))))))))

(deftest table-remapper-defers-failed-read-test
  (let [database (mt/db)
        venues   (t2/select-one :model/Table :id (mt/id :venues))]
    (mt/with-dynamic-fn-redefs [ws.table-remapping/workspace-table-remapper (fn [_db-id] (throw (ex-info "no remappings" {})))]
      (testing "table-remapper returns a function that throws what the read threw"
        (let [remap-table (fetch-metadata/table-remapper database)]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no remappings"
                                (remap-table {:schema "PUBLIC" :name "VENUES"})))))
      (testing "sync-table-metadata! still reaches its foreign key step"
        (let [fk-syncs (atom 0)
              original (mt/original-fn #'sync-fks/sync-fks-for-table!)]
          (mt/with-dynamic-fn-redefs [sync-fks/sync-fks-for-table! (fn [& args]
                                                                     (swap! fk-syncs inc)
                                                                     (apply original args))]
            (sync-metadata/sync-table-metadata! venues)
            (is (= 1 @fk-syncs))))))))
