(ns ^:mb/driver-tests metabase.driver.sql-jdbc.sync.describe-database-test
  {:clj-kondo/config '{:linters
                       ;; allowing this for now since sync doesn't work with Metadata Providers
                       {:discouraged-var {metabase.test/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sql-jdbc.sync.describe-database-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.driver :as driver]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.one-off-dbs :as one-off-dbs]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.util.log :as log]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (java.sql Connection ResultSet SQLException SQLSyntaxErrorException SQLTimeoutException)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :plugins))

(deftest ^:parallel simple-select-probe-query-test
  (is (= ["SELECT TRUE AS \"_\" FROM \"schema\".\"wow\" WHERE 1 <> 1 LIMIT 0"]
         (sql-jdbc.describe-database/simple-select-probe-query :sql "schema" "wow"))))

(deftest ^:parallel simple-select-probe-query-test-2
  ;; this is mostly a sanity check against some of our known drivers so ok to hardcode driver names.
  (testing "real drivers produce correct query"
    (are [driver] (= ["SELECT TRUE AS \"_\" FROM \"schema\".\"wow\" WHERE 1 <> 1 LIMIT 0"]
                     (sql-jdbc.describe-database/simple-select-probe-query driver "schema" "wow"))
      :h2
      ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
      #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
      :postgres)))

(defn- uses-default-have-select-privilege?
  "Whether `driver` checks SELECT privileges the default way, which is by running the probe query."
  [driver]
  (identical? (get-method sql-jdbc.sync.interface/have-select-privilege? :sql-jdbc)
              (get-method sql-jdbc.sync.interface/have-select-privilege? driver)))

(deftest ^:parallel simple-select-probe-query-test-3
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                             :+fns    [uses-default-have-select-privilege?]})
    (testing "simple-select-probe-query shouldn't actually return any rows"
      (let [{:keys [name schema]} (t2/select-one :model/Table :id (mt/id :venues))
            [sql]                 (sql-jdbc.describe-database/simple-select-probe-query driver/*driver* schema name)]
        (is (= []
               (mt/rows (qp/process-query (mt/native-query {:query sql})))))))))

(defn- sql-jdbc-drivers-with-default-describe-database-impl
  "All SQL JDBC drivers that use the default SQL JDBC implementation of `describe-database`. (As far as I know, this is
  all of them.)"
  []
  (conj (set
         (filter
          #(identical? (get-method driver/describe-database* :sql-jdbc) (get-method driver/describe-database* %))
          (descendants driver/hierarchy :sql-jdbc)))
        ;; redshift wraps the default implementation, but additionally filters tables according to the database name
        :redshift))

(defn- uses-fast-active-tables?
  "Whether sync lists `driver`'s tables with `fast-active-tables`."
  [driver]
  (and (identical? (get-method driver/describe-database* :sql-jdbc)
                   (get-method driver/describe-database* driver))
       (identical? (get-method sql-jdbc.sync.interface/active-tables :sql-jdbc)
                   (get-method sql-jdbc.sync.interface/active-tables driver))))

(deftest fast-active-tables-test
  ;; H2 has schemas, so `fast-active-tables` works on it, though its own sync lists tables another way
  (mt/test-drivers (conj (mt/normal-driver-select {:+parent :sql-jdbc
                                                   :+fns    [uses-fast-active-tables?]})
                         :h2)
    (let [test-data-tables [:categories :checkins :orders :people :products :reviews :users :venues]]
      (is (set/subset? (t2/select-fn-set :name :model/Table :id [:in (map mt/id test-data-tables)])
                       (sql-jdbc.execute/do-with-connection-with-options
                        driver/*driver*
                        (mt/id)
                        nil
                        (fn [^Connection conn]
                          (into #{}
                                (map :name)
                                (sql-jdbc.describe-database/fast-active-tables driver/*driver* conn nil nil)))))))))

(deftest ^:parallel post-filtered-active-tables-test
  (is (set/subset? #{"CATEGORIES" "CHECKINS" "ORDERS" "PEOPLE" "PRODUCTS"
                     "REVIEWS" "USERS" "VENUES"}
                   (sql-jdbc.execute/do-with-connection-with-options
                    :h2
                    (mt/id)
                    nil
                    (fn [^Connection conn]
                      (->> (into [] (sql-jdbc.describe-database/post-filtered-active-tables
                                     :h2 conn nil nil))
                           (map :name)
                           set))))))

(deftest ^:parallel describe-database-test
  (is (set/subset? #{{:name "USERS", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "VENUES", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "CATEGORIES", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "CHECKINS", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "ORDERS", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "PEOPLE", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "PRODUCTS", :schema "PUBLIC", :description nil, :is_writable true}
                     {:name "REVIEWS", :schema "PUBLIC", :description nil, :is_writable true}}
                   (into #{} (:tables (sql-jdbc.describe-database/describe-database :h2 (lib.metadata/database (mt/metadata-provider))))))))

(defn- describe-database-with-open-resultset-count!
  "Just like `describe-database`, but instead of returning the database description returns the number of ResultSet
  objects the sync process left open. Make sure you wrap ResultSets with `with-open`! Otherwise some JDBC drivers like
  Oracle and Redshift will keep open cursors indefinitely."
  [driver db]
  (let [orig-result-set-seq (mt/original-fn #'jdbc/result-set-seq)
        resultsets          (atom [])]
    ;; swap out `jdbc/result-set-seq` which is what ultimately gets called on result sets with a function that will
    ;; stash the ResultSet object in an atom so we can check whether its closed later
    (mt/with-dynamic-fn-redefs [jdbc/result-set-seq (fn [^ResultSet rs & more]
                                                      (swap! resultsets conj rs)
                                                      (apply orig-result-set-seq rs more))]
      ;; taking advantage of the fact that `sql-jdbc.describe-database/describe-database` can accept JBDC connections
      ;; instead of databases; by doing this we can keep the connection open and check whether resultsets are still
      ;; open before they would normally get closed
      (sql-jdbc.execute/do-with-connection-with-options
       driver
       (driver.u/ensure-lib-database db)
       nil
       (fn [_conn]
         ;; `:tables` is a reducible -- realize it so `active-tables` actually opens (and closes) its ResultSets
         (let [_ (into [] (:tables (sql-jdbc.describe-database/describe-database driver (driver.u/ensure-lib-database db))))]
           (reduce + (for [^ResultSet rs @resultsets]
                       (if (.isClosed rs) 0 1)))))))))

(defn- count-active-tables-in-db
  [db-id]
  (t2/count :model/Table
            :db_id  db-id
            :active true))

(deftest sync-only-accessable
  (one-off-dbs/with-blank-db
    (doseq [statement ["set db_close_delay -1;"
                       "drop table if exists \"birds\";"
                       "create table \"birds\" ();"]]
      (jdbc/execute! one-off-dbs/*conn* [statement]))
    (sync/sync-database! (mt/id))
    (is (= 1 (count-active-tables-in-db (mt/id))))
    ;; We have to mock this as H2 doesn't have the notion of a user connecting to it
    (with-redefs [sql-jdbc.sync.interface/have-select-privilege? (constantly false)]
      (sync/sync-database! (mt/id))
      (is (= 0 (count-active-tables-in-db (mt/id)))
          "We shouldn't sync tables for which we don't have select privilege"))))

(deftest dont-leak-resultsets-test
  (mt/test-drivers (sql-jdbc-drivers-with-default-describe-database-impl)
    (testing (str "make sure that running the sync process doesn't leak cursors because it's not closing the ResultSets. "
                  "See issues #4389, #6028, and #6467 (Oracle) and #7609 (Redshift)")
      (is (= 0
             (describe-database-with-open-resultset-count! driver/*driver* (mt/db)))))))

(defn- sync-and-assert-filtered-tables! [database assert-table-fn]
  (mt/with-model-cleanup [:model/Database :model/Secret]
    (let [[db-filtered] (database/create-databases! [database])]
      (sync/sync-database! (:id db-filtered) {:scan :schema})
      (let [tables (t2/select :model/Table :db_id (u/the-id db-filtered))]
        (doseq [table tables]
          (assert-table-fn table))))))

(defn- find-schema-filters-prop [driver]
  (first (filter (fn [conn-prop]
                   (= :schema-filters (keyword (:type conn-prop))))
                 (driver/connection-properties driver))))

(defn- schema-filtering-drivers []
  (set (for [driver (mt/normal-drivers)
             :when  (driver.u/find-schema-filters-prop driver)]
         driver)))

(defmethod driver/database-supports? [::driver/driver ::database-schema-filtering-test]
  [_driver _feature _database]
  true)

;;; These drivers are tested separately because they take too long and flake in CI
(doseq [driver [:bigquery-cloud-sdk :redshift :databricks]]
  (defmethod driver/database-supports? [driver ::database-schema-filtering-test]
    [_driver _feature _database]
    false))

(defmulti filtered-db-details
  "Returns database details for the filtered database tests."
  {:arglists '([driver filter-type-prop filter-type patterns-type-prop pattern])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod filtered-db-details :default
  [_driver filter-type-prop filter-type patterns-type-prop pattern]
  (-> (mt/db)
      :details
      (assoc filter-type-prop filter-type
             patterns-type-prop pattern)))

(defmethod filtered-db-details :snowflake
  [_driver filter-type-prop filter-type patterns-type-prop pattern]
  (-> (mt/db)
      :details
      (assoc filter-type-prop filter-type
             patterns-type-prop pattern)
      (dissoc :private-key-id)
      (assoc :private-key-options "uploaded"
             :private-key-value (mt/priv-key->base64-uri (tx/db-test-env-var-or-throw :snowflake :private-key))
             :use-password false)))

(defmethod filtered-db-details :athena
  [driver filter-type-prop filter-type patterns-type-prop pattern]
  ;; A Specific database takes precedence over the schema filters and syncs its tables without a schema.
  (-> ((get-method filtered-db-details :default) driver filter-type-prop filter-type patterns-type-prop pattern)
      (dissoc :dbname)))

(deftest database-schema-filtering-test
  (mt/test-drivers (set/intersection (schema-filtering-drivers)
                                     (mt/normal-drivers-with-feature ::database-schema-filtering-test))
    (let [driver             (driver.u/database->driver (mt/db))
          schema-filter-prop (find-schema-filters-prop driver)
          filter-type-prop   (keyword (str (:name schema-filter-prop) "-type"))
          patterns-type-prop (keyword (str (:name schema-filter-prop) "-patterns"))]
      (testing "Filtering connections for schemas works as expected"
        (testing " with an inclusion filter"
          (sync-and-assert-filtered-tables!
           {:name    (format "Test %s DB with dataset inclusion filters" driver)
            :engine  driver
            :details (filtered-db-details driver filter-type-prop "inclusion"
                                          patterns-type-prop "public.s*,public.v*,public.2*")}
           (fn [{schema-name :schema}]
             (testing (format "schema name = %s" (pr-str schema-name))
               (is (contains? #{\s \v \2} (first schema-name)))))))
        (testing " with an exclusion filter"
          (sync-and-assert-filtered-tables!
           {:name    (format "Test %s DB with dataset exclusion filters" driver)
            :engine  driver
            :details (filtered-db-details driver filter-type-prop "exclusion"
                                          patterns-type-prop "v*")}
           (fn [{schema-name :schema}]
             (testing (format "schema name = %s" (pr-str schema-name))
               (is (not= \v (first schema-name)))))))))))

(deftest have-select-privilege?-test
  (testing "checking select privilege works with and without auto commit (#36040)"
    (let [default-have-select-privilege?
          #(identical? (get-method sql-jdbc.sync.interface/have-select-privilege? :sql-jdbc)
                       (get-method sql-jdbc.sync.interface/have-select-privilege? %))]
      (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                                 :+fns [default-have-select-privilege?]})
        (let [{schema :schema, table-name :name} (t2/select-one :model/Table :id (mt/id :checkins))]
          (qp.store/with-metadata-provider (mt/id)
            (testing (sql-jdbc.describe-database/simple-select-probe-query driver/*driver* schema table-name)
              (doseq [auto-commit [true false]]
                (testing (pr-str {:auto-commit auto-commit :schema schema :name table-name})
                  (sql-jdbc.execute/do-with-connection-with-options
                   driver/*driver*
                   (mt/id)
                   nil
                   (fn [^Connection conn]
                     ;; Databricks does not support setting auto commit to false. Catching the setAutoCommit
                     ;; exception results in testing the true value only.
                     (try
                       (.setAutoCommit conn auto-commit)
                       (catch Exception _
                         (log/trace "Failed to set auto commit.")))
                     (is (false? (sql-jdbc.sync.interface/have-select-privilege?
                                  driver/*driver* conn schema (str table-name "_should_not_exist"))))
                     (is (true? (sql-jdbc.sync.interface/have-select-privilege?
                                 driver/*driver* conn schema table-name))))))))))))))

;;; TODO: fix and change this to test on (mt/sql-jdbc-drivers)
(deftest sync-table-with-backslash-test
  ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
  #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
  ;; MotherDuck has its own PK and FK queries
  (mt/test-drivers #{:postgres :motherduck}
    (testing "table with backslash in name, PKs, FKS are correctly synced"
      (mt/with-temp-test-data [["human\\race"
                                [{:field-name "humanraceid" :base-type :type/Integer :pk? true}
                                 {:field-name "race" :base-type :type/Text}]
                                [[1 "homo sapiens"]]]
                               ["citizen"
                                [{:field-name "citizen\\id" :base-type :type/Integer :pk? true}
                                 {:field-name "race\\id" :base-type :type/Integer :fk "human\\race"}]
                                [[1 1]]]]
        (let [tables            (t2/select :model/Table :db_id (mt/id))
              field-name->field (t2/select-fn->fn :name identity :model/Field :table_id [:in (map :id tables)])]
          (is (= #{"human\\race" "citizen"} (set (map :name tables))))
          (is (= #{"humanraceid" "citizen\\id" "race" "race\\id"}
                 (set (keys field-name->field))))
          (is (= (get-in field-name->field ["humanraceid" :id])
                 (get-in field-name->field ["race\\id" :fk_target_field_id]))))))))

(deftest resilient-to-conn-close?-test
  (testing "checking sync is resilient to connections being closed during [have-select-privilege?]"
    (let [jdbc-describe-database #(identical? (get-method driver/describe-database* :sql-jdbc)
                                              (get-method driver/describe-database* %))]
      (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc
                                                 :+fns [jdbc-describe-database]
                                                 :-features [:table-privileges]})
        (let [closed-first (volatile! false)
              execute-select-probe-query (mt/original-fn #'sql-jdbc.describe-database/execute-select-probe-query)
              all-tables (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider)))]
          (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/execute-select-probe-query
                                      (fn [driver ^Connection conn query]
                                        (when-not @closed-first
                                          (vreset! closed-first true)
                                          (.close conn))
                                        (execute-select-probe-query driver conn query))]
            (let [table-names #(into #{} (map :name) (:tables %))
                  all-tables-sans-one (table-names (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider))))]
              ;; there is at maximum one missing table
              (is (>= 1 (count (set/difference all-tables all-tables-sans-one)))))))))))

(defn- run-retry-have-select-privilege!
  [probe-errors query-canceled? probe-error-fn]
  (let [{schema :schema, table-name :name} (t2/select-one :model/Table :id (mt/id :checkins))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver/*driver* (mt/id) nil
     (fn [^Connection conn]
       (let [select-probes (atom 0)]
         ;; query-canceled? is a multimethod, so we can't use with-dynamic-fn-redefs for the pair.
         (with-redefs [sql-jdbc.describe-database/execute-select-probe-query
                       (fn [_driver conn' [sql]]
                         (let [n (swap! select-probes inc)]
                           (when (< n probe-errors)
                             (probe-error-fn conn' sql n))))
                       driver/query-canceled? query-canceled?]
           [(try
              (sql-jdbc.sync/have-select-privilege? driver/*driver* conn schema table-name)
              (catch SQLException e
                e))
            @select-probes]))))))

(deftest retry-have-select-privilege-test
  (mt/test-drivers (mt/normal-driver-select
                    {:+parent :sql-jdbc
                     :+fns [#(identical? (get-method sql-jdbc.sync/have-select-privilege? :sql-jdbc)
                                         (get-method sql-jdbc.sync/have-select-privilege? %))]
                     :-features [:table-privileges]})
    (letfn [(probe-error-fn [^Connection conn sql _attempt]
              (.close conn)
              (.prepareStatement conn sql))]
      (testing "we will retry syncing a table once if the connection is closed"
        (let [[result probes] (run-retry-have-select-privilege! 2 (constantly false) probe-error-fn)]
          (is (true? result))
          (is (= 2 probes))))
      (testing "we will only retry syncing a table if the connection is closed"
        (let [[result probes] (run-retry-have-select-privilege! 2 (constantly false) (fn [_conn _sql _attempt]
                                                                                       (throw (ex-info "not connection closed error" {}))))]
          (is (false? result))
          (is (= 1 probes))))
      (testing "we won't retry syncing a table more than once, and throw if the connection is still closed (#61709)"
        (let [[result probes] (run-retry-have-select-privilege! 3 (constantly false) probe-error-fn)]
          (is (instance? SQLException result))
          (is (= 2 probes))))
      (testing "we won't retry syncing a table if the probe query was canceled"
        (let [[result probes] (run-retry-have-select-privilege! 3 (constantly true) probe-error-fn)]
          (is (true? result))
          (is (= 1 probes))))
      (testing "a canceled probe keeps the table if the database becomes reachable after the retry"
        (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/database-reachable? (constantly true)]
          (let [[result probes] (run-retry-have-select-privilege!
                                 4
                                 (fn [_driver e] (instance? SQLTimeoutException e))
                                 (fn [conn sql attempt]
                                   (if (= 3 attempt)
                                     (throw (SQLTimeoutException.))
                                     (probe-error-fn conn sql attempt))))]
            (is (true? result))
            (is (= 3 probes))))))))

(deftest sync-keeps-tables-when-select-probe-loses-connection-test
  (mt/test-drivers (mt/normal-driver-select
                    {:+parent :sql-jdbc
                     :+fns [#(identical? (get-method sql-jdbc.sync/have-select-privilege? :sql-jdbc)
                                         (get-method sql-jdbc.sync/have-select-privilege? %))
                            #(identical? (get-method driver/describe-database* :sql-jdbc)
                                         (get-method driver/describe-database* %))]
                     :-features [:table-privileges]})
    (mt/with-temp-copy-of-db
      (let [table-name        (t2/select-one-fn :name :model/Table :id (mt/id :venues))
            probe             (mt/original-fn #'sql-jdbc.describe-database/execute-select-probe-query)
            sync!             (fn [before-table-probe]
                                (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/execute-select-probe-query
                                                            (fn [driver conn [sql :as query]]
                                                              (when (str/includes? sql table-name)
                                                                (before-table-probe conn))
                                                              (probe driver conn query))]
                                  (sync/sync-db-metadata! (mt/id))))
            sync-tables-error (fn [results]
                                (some (fn [[step-name {:keys [throwable]}]]
                                        (when (= "sync-tables" step-name)
                                          throwable))
                                      (:steps results)))
            active?           #(t2/select-one-fn :active :model/Table :id (mt/id :venues))]
        (testing "a probe whose connection is closed on every attempt, while new connections open, reports no SELECT privileges"
          (let [results (sync! (fn [^Connection conn]
                                 (.close conn)))]
            (is (nil? (sync-tables-error results)))
            (is (false? (active?)))))
        (testing "a probe whose connection is closed once is retried on a fresh connection"
          (let [closed? (volatile! false)
                results (sync! (fn [^Connection conn]
                                 (when-not @closed?
                                   (vreset! closed? true)
                                   (.close conn))))]
            (is (nil? (sync-tables-error results)))
            (is (true? (active?)))))
        (testing "a probe whose connection is closed while no new connection opens fails table sync and keeps the table active (#61709)"
          (let [outage?     (volatile! false)
                data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)
                results     (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                                        (fn [driver db options]
                                                          (when @outage?
                                                            (throw (SQLException. "Connection refused" "08001")))
                                                          (data-source driver db options))]
                              (sync! (fn [^Connection conn]
                                       (vreset! outage? true)
                                       (.close conn))))]
            (is (instance? SQLException (sync-tables-error results)))
            (is (true? (active?)))))
        (testing "a probe whose connection is closed by an outage that ends before the reachability check keeps the table active"
          (let [outage?     (volatile! false)
                probes      (volatile! 0)
                data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)
                results     (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                                        (fn [driver db options]
                                                          (when @outage?
                                                            (throw (SQLException. "Connection refused" "08001")))
                                                          (data-source driver db options))]
                              (sync! (fn [^Connection conn]
                                       (case (long (vswap! probes inc))
                                         1 (do (vreset! outage? true)
                                               (.close conn))
                                         2 (vreset! outage? false)
                                         nil))))]
            (is (nil? (sync-tables-error results)))
            (is (true? (active?)))))
        (testing "a probe that fails on an open connection reports no SELECT privileges"
          (let [results (sync! (fn [_conn]
                                 (throw (SQLSyntaxErrorException. "SELECT command denied" "42000" 1142))))]
            (is (nil? (sync-tables-error results)))
            (is (false? (active?)))))))))

(deftest describe-database-tables-probe-inside-resilient-context-test
  (mt/test-drivers (mt/normal-driver-select
                    {:+parent :sql-jdbc
                     :+fns [#(identical? (get-method sql-jdbc.sync/have-select-privilege? :sql-jdbc)
                                         (get-method sql-jdbc.sync/have-select-privilege? %))]
                     :-features [:table-privileges]})
    (testing "reducing describe-database tables does not request resilient connections outside resilient context (#76902)"
      (mt/with-log-messages-for-level [log-messages :warn]
        (let [tables (into [] (:tables (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider)))))]
          (is (seq tables))
          (is (empty? (filter #(re-find #"not in a resilient context" (str (:message %))) (log-messages)))))))))

(deftest describe-database-does-not-log-confirmed-select-privileges-at-info-test
  (mt/test-drivers (mt/normal-driver-select
                    {:+parent :sql-jdbc
                     :+fns [#(identical? (get-method sql-jdbc.sync/have-select-privilege? :sql-jdbc)
                                         (get-method sql-jdbc.sync/have-select-privilege? %))]
                     :-features [:table-privileges]})
    (testing "confirmed SELECT privileges are not logged at info level for every table (#74779)"
      (mt/with-log-messages-for-level [log-messages :info]
        (let [tables (into [] (:tables (driver/describe-database driver/*driver* (lib.metadata/database (mt/metadata-provider)))))]
          (is (seq tables))
          (is (empty? (filter #(re-find #"SELECT privileges confirmed" (str (:message %))) (log-messages)))))))))

(deftest ^:parallel row-count-estimates-test
  (testing "The counts by key, without the rows whose count is nil or 0, as on Postgres"
    (is (= {["s" "venues"] 100
            ["o" "venues"] 18000
            ["s" "big"]    7}
           (sql-jdbc.sync/row-count-estimates
            (juxt :schema :name) :n
            [{:schema "s" :name "venues" :n 100}
             {:schema "o" :name "venues" :n (biginteger 18000)}
             {:schema "s" :name "big" :n 7M}
             {:schema "s" :name "empty" :n 0}
             {:schema "s" :name "a_view" :n nil}])))))

(driver/register! ::estimating-driver, :parent :sql-jdbc, :abstract? true)

(defmethod driver/database-supports? [::estimating-driver :metadata/table-row-count-estimates]
  [_driver _feature _database]
  true)

(driver/register! ::driver-without-estimates, :parent :sql-jdbc, :abstract? true)

(deftest ^:parallel with-row-count-estimates-test
  (let [tables [{:schema "s" :name "venues"} {:schema "s" :name "empty"}]
        with-estimates (fn [driver read-estimates table-key]
                         (into [] (sql-jdbc.sync/with-row-count-estimates
                                    driver "database d" read-estimates table-key tables)))]
    (testing "A table with no estimate gets nil, so that sync clears a stored one"
      (is (= [{:schema "s" :name "venues" :estimated_row_count 100}
              {:schema "s" :name "empty" :estimated_row_count nil}]
             (with-estimates ::estimating-driver (constantly {["s" "venues"] 100}) (juxt :schema :name)))))
    (testing "The key of a table is the caller's, such as the name alone"
      (is (= [{:schema "s" :name "venues" :estimated_row_count 100}
              {:schema "s" :name "empty" :estimated_row_count nil}]
             (with-estimates ::estimating-driver (constantly {"venues" 100}) :name))))
    (testing "A driver without :metadata/table-row-count-estimates reads none"
      (let [read? (atom false)]
        (is (= tables
               (with-estimates ::driver-without-estimates #(do (reset! read? true) {"venues" 100}) :name)))
        (is (false? @read?))))))

(deftest with-row-count-estimates-failed-read-test
  (testing "A failed read is logged with the database; the tables come without the key, so sync keeps the estimates"
    (let [tables [{:schema "s" :name "venues"}]]
      (mt/with-log-messages-for-level [messages [metabase.driver.sql-jdbc.sync.describe-database :warn]]
        (is (= tables
               (into [] (sql-jdbc.sync/with-row-count-estimates
                          ::estimating-driver "database d" #(throw (ex-info "no estimates" {})) :name tables))))
        (is (some #(= "Could not read the row count estimates of the tables of database d" (:message %))
                  (messages)))))))
