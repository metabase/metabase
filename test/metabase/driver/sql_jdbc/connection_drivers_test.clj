(ns ^:mb/driver-tests metabase.driver.sql-jdbc.connection-drivers-test
  "The tests from [[metabase.driver.sql-jdbc.connection-test]] that exercise database drivers."
  {:clj-kondo/config '{:linters
                       ;; allowing this for now since we sorta need to put real DBs in the app DB to test the DB ID
                       ;; -> connection pool stuff
                       {:discouraged-var {metabase.test/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sql-jdbc.connection-drivers-test]}
                                                   metabase.test.data/run-mbql-query {:namespaces [metabase.driver.sql-jdbc.connection-drivers-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase.app-db.core :as mdb]
   [metabase.auth-provider.core :as auth-provider]
   [metabase.config.core :as config]
   [metabase.core.core :as mbc]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.connection.workspaces :as driver.w]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.connection-test :as connection-test]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel :as ssh]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel-test :as ssh-test]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.global-system.system :as system]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2])
  (:import
   (com.google.common.cache Cache)
   (com.mchange.v2.c3p0 DataSources)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db) ssh-test/do-with-mock-servers)

(defn- cached-hash
  "The details hash recorded for the open pool under `cache-key`."
  [cache-key]
  (get-in (#'sql-jdbc.conn/pools-state) [:hashes cache-key]))

(deftest disallowed-connection-parameters-checked-before-connecting-test
  ;; `validate-db-details!` only runs when a connection is tested. A database that never was -- saved before a
  ;; parameter was disallowed, imported through serialization, provisioned from a config file -- must still be refused
  ;; when its pool is created.
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (doseq [details [{:host "db.example.com" :port 5432 :dbname "db" :additional-options "socketFactory=a.b.C"}
                     ;; several drivers hand detail keys they do not recognize to the client as connection properties
                     {:host "db.example.com" :port 5432 :dbname "db" :sslfactory "a.b.C"}]]
      (testing (pr-str details)
        (testing "when a connection pool is created"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"dangerous"
               (#'sql-jdbc.conn/create-pool! (driver.u/ensure-lib-database (t2/instance :model/Database {:id      Integer/MAX_VALUE
                                                                                                         :engine  driver/*driver*
                                                                                                         :details details}))))))
        (testing "when a connection is tested"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"dangerous"
               (sql-jdbc.conn/with-connection-spec-for-testing-connection [_spec [driver/*driver* details]]
                 ::reached))))))))

(defn- native-select-1
  "A native `SELECT 1` on the Database with `db-id`."
  [db-id]
  (lib/native-query (lib-be/application-database-metadata-provider db-id) "SELECT 1"))

(defn- open-pool?
  "Whether a default connection pool for the Database with `db-id` is cached."
  [db-id]
  (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) [db-id :default]))

(deftest stub-database-has-no-connection-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver*, :details {}, :is_stub true}]
      (testing "a query on a stub database is refused before a connection pool is made"
        (let [pools-made   (atom 0)
              create-pool! (mt/original-fn #'sql-jdbc.conn/create-pool!)]
          (mt/with-dynamic-fn-redefs [sql-jdbc.conn/create-pool! (fn [database & more]
                                                                   (swap! pools-made inc)
                                                                   (apply create-pool! database more))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"placeholder with no connection details"
                                  (qp/process-query (native-select-1 db-id)))))
          (is (zero? @pools-made))))
      (testing "a connection pool is never made for a stub database"
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              #"placeholder with no connection details"
                              (#'sql-jdbc.conn/create-pool! (driver.u/lib-database db-id))))))))

(deftest stub-database-read-before-it-became-a-stub-has-no-connection-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver*, :details (:details (mt/db))}]
      (lib-be/with-metadata-provider-cache
        (let [before (lib.metadata/database (lib-be/application-database-metadata-provider db-id))]
          (sql-jdbc.conn/db->pooled-connection-spec before)
          ;; what `stub-databases!` does: empty the details, then close the pools once it commits
          (t2/update! :model/Database :id db-id {:is_stub true, :details {}})
          (sql-jdbc.conn/invalidate-pool-for-db! db-id)
          (testing "a connection asked for with the Database as it was before it became a stub is refused"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"placeholder with no connection details"
                                  (sql-jdbc.conn/db->pooled-connection-spec before)))
            (is (not (open-pool? db-id))))
          (testing "a query whose cached metadata was read before the Database became a stub is refused"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"placeholder with no connection details"
                                  (qp/process-query (native-select-1 db-id))))
            (is (not (open-pool? db-id)))))))))

(deftest stub-database-made-while-its-pool-is-made-has-no-connection-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (mt/with-temp [:model/Database {db-id :id} {:engine driver/*driver*, :details (:details (mt/db))}]
      (testing "a pool made while the Database became a stub is closed, not kept"
        (let [create-pool! (mt/original-fn #'sql-jdbc.conn/create-pool!)]
          (mt/with-dynamic-fn-redefs [sql-jdbc.conn/create-pool! (fn [database & more]
                                                                   (u/prog1 (apply create-pool! database more)
                                                                     (t2/update! :model/Database :id db-id
                                                                                 {:is_stub true, :details {}})))]
            (is (thrown-with-msg? clojure.lang.ExceptionInfo
                                  #"placeholder with no connection details"
                                  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))))))
        (is (not (open-pool? db-id)))))))

(deftest disallowed-connection-parameters-from-auth-provider-test
  ;; an auth provider's response is merged into the details (see [[driver/incorporate-auth-provider-details]]), so it
  ;; can set a connection parameter the user never could
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (let [details {:host              "db.example.com"
                   :port              5432
                   :dbname            "db"
                   :use-auth-provider true
                   :auth-provider     "http"
                   :http-auth-url     "https://auth.example.com/token"}]
      (mt/with-dynamic-fn-redefs [auth-provider/fetch-auth (constantly {:sslfactory "a.b.C"})]
        (testing "when a connection pool is created"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"dangerous"
               (#'sql-jdbc.conn/create-pool! (driver.u/ensure-lib-database (t2/instance :model/Database {:id      Integer/MAX_VALUE
                                                                                                         :engine  driver/*driver*
                                                                                                         :details details}))))))
        (testing "when a connection is tested"
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo #"dangerous"
               (sql-jdbc.conn/with-connection-spec-for-testing-connection [_spec [driver/*driver* details]]
                 ::reached))))))))

(deftest db->pooled-connection-spec-test
  (mt/test-driver :h2
    (testing "creating and removing specs works"
      ;; need to create a new, nonexistent h2 db
      (let [destroyed?         (atom false)
            original-destroy   (mt/original-fn #'sql-jdbc.conn/destroy-pool!)
            pool-cache-key     @#'sql-jdbc.conn/pool-cache-key
            connection-details {:db "mem:connection_test"}
            spec               (mdb/spec :h2 connection-details)]
        (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [id destroyed-spec]
                                                                  (original-destroy id destroyed-spec)
                                                                  (reset! destroyed? true))]
          (sql-jdbc.execute/do-with-connection-with-options
           :h2
           spec
           {:write? true}
           (fn [conn]
             (next.jdbc/execute! conn ["CREATE TABLE birds (name varchar)"])
             (next.jdbc/execute! conn ["INSERT INTO birds values ('rasta'),('lucky')"])
             (mt/with-temp [:model/Database database {:engine :h2, :details connection-details}]
               (let [cache-key (pool-cache-key (driver.u/ensure-lib-database database))]
                 (testing "database id is not in our connection map initially"
                   ;; deref'ing a var to get the atom. looks weird
                   (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) cache-key))))
                 (testing "when getting a pooled connection it is now in our connection map"
                   (let [stored-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database))
                         birds       (jdbc/query stored-spec ["SELECT * FROM birds"])]
                     (is (seq birds))
                     (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) cache-key))))
                 (testing "and is no longer in our connection map after cleanup"
                   (driver/notify-database-updated :h2 (driver.u/lib-database (:id database)))
                   (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) cache-key))))
                 (testing "the pool has been destroyed"
                   (is @destroyed?)))))))))))

(deftest connection-type-pool-separation-test
  (mt/test-driver :h2
    (when config/ee-available?
      (mt/with-premium-features #{:writable-connection}
        (testing "Different connection types get separate pools for the same database"
          (let [read-details  {:db "mem:read_pool_test"}
                write-details {:db "mem:write_pool_test"}
                spec          (mdb/spec :h2 read-details)]
            ;; Create an in-memory H2 db we can use for the test
            (sql-jdbc.execute/do-with-connection-with-options
             :h2
             spec
             {:write? true}
             (fn [conn]
               (next.jdbc/execute! conn ["CREATE TABLE IF NOT EXISTS test_tbl (id int)"])
               ;; Use snake_case for column name since deftransforms uses snake_case keys
               (mt/with-temp [:model/Database database {:engine             :h2
                                                        :details            read-details
                                                        :write_data_details write-details}]
                 (let [db-id             (u/the-id database)
                       default-cache-key [db-id :default]
                       write-cache-key   [db-id :write-data]]
                   ;; Ensure pools are cleared
                   (sql-jdbc.conn/invalidate-pool-for-db! (:id database))
                   (testing "initially no pools exist"
                     (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key)))
                     (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key))))
                   (testing "getting a default connection creates only the default pool"
                     (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database))
                     (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key))
                     (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key))))
                   (testing "getting a write connection creates a separate write pool"
                     (driver.conn/with-write-connection
                       (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database)))
                     (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key))
                     (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key)))
                   (testing "the two pools are different objects"
                     (let [default-pool (get (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key)
                           write-pool   (get (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key)]
                       (is (some? default-pool))
                       (is (some? write-pool))
                       (is (not (identical? default-pool write-pool)))))
                   ;; Cleanup
                   (sql-jdbc.conn/invalidate-pool-for-db! (:id database))))))))))))

(deftest write-connection-reuses-default-pool-when-unconfigured-test
  (mt/test-driver :h2
    (testing "When write-data-details is not configured, with-write-connection reuses the default pool"
      (mt/with-temp [:model/Database database {:engine :h2
                                               :details {:db "mem:no_write_details_test"}}]
        (let [db-id (u/the-id database)
              default-cache-key [db-id :default]
              write-cache-key [db-id :write-data]]
          (sql-jdbc.conn/invalidate-pool-for-db! (:id database))
          (testing "get the default pool"
            (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database))
            (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key)))
          (testing "with-write-connection reuses the default pool, no duplicate created"
            (let [default-pool (get (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key)
                  write-pool (driver.conn/with-write-connection
                               (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database)))]
              (is (identical? default-pool write-pool)
                  "Should return the exact same pool object")
              (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key))
                  "No separate write pool entry should exist")))
          (sql-jdbc.conn/invalidate-pool-for-db! (:id database)))))))

(deftest write-pool-uses-write-details-test
  (mt/test-driver :h2
    (when config/ee-available?
      (mt/with-premium-features #{:writable-connection}
        (testing "Write connection pool uses :write-data-details when available"
          (let [read-details  {:db "mem:read_details_db"}
                write-details {:db "mem:write_details_db"}]
            ;; Use snake_case for column name since deftransforms uses snake_case keys
            (mt/with-temp [:model/Database database {:engine             :h2
                                                     :details            read-details
                                                     :write_data_details write-details}]
              (let [db-id (u/the-id database)]
                ;; Ensure pools are cleared
                (sql-jdbc.conn/invalidate-pool-for-db! (:id database))
                (testing "jdbc-spec-hash differs between default and write connection types"
                  (let [default-hash (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database database))
                        write-hash   (driver.conn/with-write-connection
                                       (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database database)))]
                    (is (integer? default-hash))
                    (is (integer? write-hash))
                    (is (not= default-hash write-hash)
                        "Hash should differ because effective-details returns different details")))
                (testing "hash cache uses composite keys"
                  ;; Get both pools
                  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database))
                  (driver.conn/with-write-connection
                    (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database)))
                  (let [default-cached-hash (cached-hash [db-id :default])
                        write-cached-hash   (cached-hash [db-id :write-data])]
                    (is (some? default-cached-hash))
                    (is (some? write-cached-hash))
                    (is (not= default-cached-hash write-cached-hash))))
                ;; Cleanup
                (sql-jdbc.conn/invalidate-pool-for-db! (:id database))))))))))

(deftest invalidate-pool-clears-all-connection-types-test
  (mt/test-driver :h2
    (when config/ee-available?
      (mt/with-premium-features #{:writable-connection :workspaces}
        (testing "invalidate-pool-for-db! clears default, write, and admin pools"
          (let [read-details  {:db "mem:invalidate_test"}
                write-details {:db "mem:invalidate_write_test"}
                admin-details {:db "mem:invalidate_admin_test"}]
            ;; Use snake_case for column names since deftransforms uses snake_case keys
            (mt/with-temp [:model/Database database {:engine             :h2
                                                     :details            read-details
                                                     :write_data_details write-details
                                                     :admin_details      admin-details}]
              (let [db-id             (u/the-id database)
                    default-cache-key [db-id :default]
                    write-cache-key   [db-id :write-data]
                    admin-cache-key   [db-id :admin]]
                (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database))
                (driver.conn/with-write-connection
                  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database)))
                (driver.conn/with-admin-connection
                  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database database)))
                (testing "all pools exist before invalidation"
                  (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key))
                  (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key))
                  (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) admin-cache-key)))
                (testing "invalidate-pool-for-db! removes all pools"
                  (sql-jdbc.conn/invalidate-pool-for-db! (:id database))
                  (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key)))
                  (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key)))
                  (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) admin-cache-key))))))))))))

(deftest ^:parallel c3p0-datasource-name-test
  (mt/test-drivers (mt/driver-select {:+parent :sql-jdbc})
    (testing "The dataSourceName c3p0 property is set properly for a database"
      (let [db         (mt/db)
            props      (sql-jdbc.conn/data-warehouse-connection-pool-properties driver/*driver* (driver.u/ensure-lib-database db))
            [_ db-nm]  (re-matches (re-pattern (format "^db-%d-%s-(.*)$" (u/the-id db) (name driver/*driver*)))
                                   (get props "dataSourceName"))]
        (is (some? db-nm))
        ;; ensure that, for any sql-jdbc driver anyway, we found *some* DB name to use in this String
        (is (not= "null" db-nm))))))

(deftest ^:parallel c3p0-datasource-name-pool-type-suffix-test
  (mt/test-driver :h2
    (when config/ee-available?
      (mt/with-premium-features #{:writable-connection}
        (testing "a non-default pool type gets a name suffix, so two pools of one warehouse never share a metrics label"
          (mt/with-temp [:model/Database database {:engine             :h2
                                                   :details            {:db "mem:pool_name_default_db"}
                                                   :write_data_details {:db "mem:pool_name_write_db"}}]
            (let [pool-name #(get (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (driver.u/ensure-lib-database database)) "dataSourceName")
                  db-id     (u/the-id database)]
              (is (= (format "db-%d-h2-mem:pool_name_default_db" db-id)
                     (pool-name)))
              (is (= (format "db-%d-h2-mem:pool_name_write_db-write" db-id)
                     (driver.conn/with-write-connection (pool-name)))))))
        (testing "a write connection without write details resolves to the default pool, so its name has no suffix"
          (mt/with-temp [:model/Database database {:engine :h2, :details {:db "mem:pool_name_default_only_db"}}]
            (let [pool-name #(get (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (driver.u/ensure-lib-database database)) "dataSourceName")
                  db-id     (u/the-id database)]
              (is (= (format "db-%d-h2-mem:pool_name_default_only_db" db-id)
                     (driver.conn/with-write-connection (pool-name))))
              (testing "but the transform pool is always separate, so its name always carries the suffix"
                (is (= (format "db-%d-h2-mem:pool_name_default_only_db-transform" db-id)
                       (driver.conn/with-transform-connection (pool-name))))))))))))

(deftest ^:parallel same-connection-details-result-in-equal-specs-test
  (testing "Two JDBC specs created with the same details must be considered equal for the connection pool cache to work correctly"
    ;; this is only really a concern for drivers like Spark SQL that create custom DataSources instead of plain details
    ;; maps -- those DataSources need to be considered equal based on the connection string/properties
    (mt/test-drivers (mt/driver-select {:+parent :sql-jdbc})
      (let [details (:details (mt/db))
            spec-1  (sql-jdbc.conn/connection-details->spec driver/*driver* details)
            spec-2  (sql-jdbc.conn/connection-details->spec driver/*driver* details)]
        (is (= spec-1 spec-2))))))

(defn- perturb-db-details [db]
  (update db
          :details
          (fn [details]
            (case driver/*driver*
              :redshift
              (assoc details :additional-options "defaultRowFetchSize=1000")

              :databricks
              (assoc details :log-level 0)

              (cond
                ;; swap localhost and 127.0.0.1
                (and (string? (:host details))
                     (str/includes? (:host details) "localhost"))
                (update details :host str/replace "localhost" "127.0.0.1")

                (and (string? (:host details))
                     (str/includes? (:host details) "127.0.0.1"))
                (update details :host str/replace "127.0.0.1" "localhost")

                :else
                (assoc details :new-config "something"))))))

(deftest connection-pool-invalidated-on-details-change
  (mt/test-drivers (mt/driver-select {:+parent :sql-jdbc})
    (testing "db->pooled-connection-spec marks a connection pool invalid if the db details map changes\n"
      (let [db                       (mt/db)
            hash-change-called-times (atom 0)
            hash-change-fn           (fn [db-id]
                                       (is (= (u/the-id db) db-id))
                                       (swap! hash-change-called-times inc)
                                       nil)
            ;; HACK: The ClickHouse driver also calls `db->pooled-connection-spec` to answer
            ;; `driver-supports? :connection-impersonation`. That perturbs the call count, so add a special case
            ;; to [[driver.u/supports?]].
            original-supports?       (mt/original-fn #'driver.u/supports?)
            supports?-fn             (fn [driver feature database]
                                       ;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
                                       (if (and #_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
                                            (= driver :clickhouse)
                                                (= feature :connection-impersonation))
                                         true
                                         (original-supports? driver feature database)))]
        (try
          (sql-jdbc.conn/invalidate-pool-for-db! (:id db))
          (mt/with-dynamic-fn-redefs [sql-jdbc.conn/log-jdbc-spec-hash-change-msg! hash-change-fn
                                      driver.u/supports?                           supports?-fn]
            (let [pool-spec-1 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))
                  db-hash-1   (cached-hash (#'sql-jdbc.conn/pool-cache-key (driver.u/ensure-lib-database db)))]
              (testing "hash value calculated correctly for new pooled conn"
                (is (some? pool-spec-1))
                (is (integer? db-hash-1))
                (is (not= 0 db-hash-1)))
              (testing "changing DB details results in hash value changing and connection being invalidated"
                (let [db-perturbed (perturb-db-details db)]
                  (testing "The calculated hash should be different"
                    (is (not= (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database db))
                              (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database db-perturbed)))))
                  (mt/with-dynamic-fn-redefs [sql-jdbc.conn/invalidate-pool-for-db! (fn [_db-id] nil)]
                    (t2/update! :model/Database :id (mt/id) {:details (:details db-perturbed)}))
                  (let [;; this call should result in the connection pool becoming invalidated, and the new hash value
                        ;; being stored based upon these updated details
                        pool-spec-2 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db-perturbed))
                        db-hash-2   (cached-hash (#'sql-jdbc.conn/pool-cache-key (driver.u/ensure-lib-database db)))]
                    ;; to throw a wrench into things, kick off a sync of the original db (unperturbed); this
                    ;; simulates a long running sync that began before the perturbed details were saved to the app DB
                    ;; the sync steps SHOULD NOT invalidate the connection pool, because doing so could cause a seesaw
                    ;; effect that continuously invalidates the connection pool on every sync step and query, which
                    ;; wreaks havoc (#18499)
                    ;; instead, the connection pool code will simply fetch the newest DatabaseInstance it
                    ;; can find in the app DB, in the case of a hash mismatch, and check AGAIN to see whether the hash
                    ;; still doesn't match (in this test case, it should actually match this time, because we updated
                    ;; the app DB with the perturbed DatabaseInstance above here)
                    ;; this should still see a hash mismatch in the case that the DB details were updated external to
                    ;; this process (i.e. by a different instance), since our in-memory hash value still wouldn't match
                    ;; even after getting the latest `DatabaseInstance`
                    (sync/sync-database! (:id db) {:scan :schema})
                    (is (some? pool-spec-2))
                    (is (= 1 @hash-change-called-times) "One hash change should have been logged")
                    (is (integer? db-hash-2))
                    (is (not= 0 db-hash-2))
                    (is (not= db-hash-1 db-hash-2)))))))
          (finally
            ;; restore the original test DB details, no matter what just happened
            (t2/update! :model/Database :id (mt/id) {:details (:details db)})))))))

;;; TODO -- this set is hardcoded in dozens of places in the codebase, we should unify them all into one single
;;; definition somewhere.
(def ^:private app-db-types
  #{:h2 :mysql :postgres})

(deftest connection-pool-does-not-cache-audit-db
  (mt/test-drivers app-db-types
    (when config/ee-available?
      ;; TODO (Cam 9/30/25) -- sort of evil to delete databases like this in a test, shouldn't we do this in a
      ;; transaction or something?
      (t2/delete! :model/Database {:where [:= :is_audit true]})
      (let [status      (mbc/ensure-audit-db-installed!)
            audit-db-id (t2/select-one-fn :id :model/Database {:where [:= :is_audit true]})
            _           (is (= :metabase-enterprise.audit-app.audit/installed status))
            _           (is (= 13371337 audit-db-id))
            first-pool  (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database audit-db-id))
            second-pool (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database audit-db-id))]
        (is (= first-pool second-pool))
        (is (not-any? (fn [[db-id _connection-type]] (= audit-db-id db-id))
                      (keys (#'sql-jdbc.conn/pool-cache-key->connection-pool))))))))

(deftest test-bad-connection-detail-acquisition
  (mt/test-drivers (mt/normal-drivers-with-feature :metabase.driver.sql-jdbc.connection-test/regular-connection-pooling)
    (let [original-details (:details (mt/db))]
      ;; Only test drivers that use a username to log in
      (when (and (:password original-details) (:user original-details))
        (mt/with-temp [:model/Database db {:engine (tx/driver), :details original-details}]
          (mt/with-db db
            (sync/sync-database! (mt/id))
            (is (= 1 (count (mt/rows (mt/run-mbql-query venues {:limit 1})))))
            (sql-jdbc.conn/invalidate-pool-for-db! (mt/id))
            (let [new-details (assoc original-details :user "baduser")
                  start (t/instant)]
              (t2/update! :model/Database :id (mt/id) {:details new-details})
              (mt/with-db (assoc db :details new-details)
                (is (thrown-with-msg? Exception #"Connections could not be acquired from the underlying database!" (mt/rows (mt/run-mbql-query venues {:limit 1}))))
                ;; Should be around 1 second
                (is (> 10 (.getSeconds (t/duration start (t/instant)))))))))))))

;;; TODO Not clear why we're only testing Postgres here, do we support Azure Managed Identity for any other app DB type?
;;; Needs a comment please.
;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest test-auth-provider-connection
  (mt/with-premium-features #{:database-auth-providers}
    (mt/test-driver :postgres
      (testing "Azure Managed Identity connections can be created and expired passwords get renewed"
        (let [db-details (:details (mt/db))
              oauth-db-details (-> db-details
                                   (dissoc :password)
                                   (assoc :use-auth-provider true
                                          :auth-provider :azure-managed-identity
                                          :azure-managed-identity-client-id "client ID"))
              ;; we return an expired token which forces a renewal when a second connection is requested
              ;; (the first time it is used without checking for expiry)
              expires-in (atom "0")
              connection-creations (atom 0)]
          (binding [u.http/*fetch-as-json* (fn [url _headers]
                                             (is (str/includes? url "client ID"))
                                             (swap! connection-creations inc)
                                             {:access_token (:password db-details)
                                              :expires_in @expires-in})]
            (mt/with-temp [:model/Database oauth-db {:engine (tx/driver), :details oauth-db-details}]
              (mt/with-db oauth-db
                (try
                  ;; since Metabase is running and using the pool of this DB, the sync might fail
                  ;; if the connection pool is shut down during the sync
                  (sync/sync-database! (mt/id))
                  (catch Exception _))
                ;; after "fixing" the expiry, we should get a connection from a pool that doesn't get shut down
                (reset! expires-in "10000")
                (sync/sync-database! (mt/id))
                (is (= [["Polo Lounge"]]
                       (mt/rows (mt/run-mbql-query venues {:filter [:= $id 60] :fields [$name]}))))
                ;; we must have created more than one connection
                (is (> @connection-creations 1))))))))))

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest ^:parallel test-aws-iam-auth-provider-connection
  (mt/with-premium-features #{:database-auth-providers}
    (testing "AWS IAM authentication for Postgres"
      (mt/test-driver :postgres
        (let [db-details (:details (mt/db))
              iam-db-details (-> db-details
                                 (dissoc :password)
                                 (assoc :use-auth-provider true
                                        :auth-provider :aws-iam
                                        :ssl true))]
          (testing "Connection spec is configured with AWS wrapper"
            (let [spec (sql-jdbc.conn/connection-details->spec :postgres iam-db-details)]
              (is (= "aws-wrapper:postgresql" (:subprotocol spec)))
              (is (= "software.amazon.jdbc.ds.AwsWrapperDataSource" (:classname spec)))
              (is (= "iam" (:wrapperPlugins spec))))))))
    (testing "AWS IAM authentication for MySQL"
      (mt/test-driver :mysql
        (let [db-details (:details (mt/db))
              iam-db-details (-> db-details
                                 (dissoc :password)
                                 (assoc :use-auth-provider true
                                        :auth-provider :aws-iam
                                        :ssl true))]
          (testing "Connection spec is configured with AWS wrapper"
            (let [spec (sql-jdbc.conn/connection-details->spec :mysql iam-db-details)]
              (is (= "aws-wrapper:mysql" (:subprotocol spec)))
              (is (= "software.amazon.jdbc.ds.AwsWrapperDataSource" (:classname spec)))
              (is (= "iam" (:wrapperPlugins spec)))
              (is (= "VERIFY_CA" (:sslMode spec))))))))))

(defmacro ^:private with-tunnel-details!
  [& body]
  `(let [original-details# (:details (mt/db))
         tunnel-db-details# (assoc original-details#
                                   :tunnel-enabled true
                                   :tunnel-host "localhost"
                                   :tunnel-auth-option "password"
                                   :tunnel-port ssh-test/ssh-mock-server-with-password-port
                                   :tunnel-user ssh-test/ssh-username
                                   :tunnel-pass ssh-test/ssh-password)]
     (try
       (sql-jdbc.conn/invalidate-pool-for-db! (mt/id))
       (t2/update! :model/Database (mt/id) {:details tunnel-db-details#})
       (mt/with-db (t2/select-one :model/Database (mt/id))
         (try
           ~@body
           (finally
             (sql-jdbc.conn/invalidate-pool-for-db! (mt/id)))))
       (finally
         (t2/update! :model/Database (mt/id) {:details original-details#})))))

(defn- check-row []
  (is (= [["Polo Lounge"]]
         (mt/rows (mt/run-mbql-query venues {:fields [$name] :filter [:= $id 60]})))))

(deftest ^:synchronized test-ssh-tunnel-connection
  (mt/test-drivers (mt/normal-driver-select {:+conn-props ["tunnel-enabled"] :+parent :sql-jdbc})
    (testing "ssh tunnel is established"
      (with-tunnel-details!
        (is (true? (driver.u/can-connect-with-details? (tx/driver) (:details (mt/db)))))
        (check-row)))))

(deftest ^:synchronized test-ssh-server-reconnection
  (mt/test-drivers (mt/normal-driver-select {:+conn-props ["tunnel-enabled"] :+parent :sql-jdbc})
    (testing "ssh tunnel is reestablished if it becomes closed, so subsequent queries still succeed"
      (with-tunnel-details!
        ;; check that some data can be queried
        (check-row)
        ;; restart the ssh server
        (ssh-test/stop-mock-servers!)
        (ssh-test/start-mock-servers!)
        ;; check the query again; the tunnel should have been reestablished
        (check-row)))))

(deftest ^:synchronized test-ssh-tunnel-reconnection
  (mt/test-drivers (mt/normal-driver-select {:+conn-props ["tunnel-enabled"] :+parent :sql-jdbc})
    (testing "ssh tunnel is reestablished if it becomes closed, so subsequent queries still succeed"
      (with-tunnel-details!
        ;; check that some data can be queried
        (check-row)
        ;; kill the ssh tunnel; fortunately, we have an existing function that can do that
        (ssh/close-tunnel! (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database (mt/db))))
        ;; check the query again; the tunnel should have been reestablished
        (check-row)))))

(defn- count-swapped-pools-for-db
  "Count the number of swapped connection pools for a given database ID.
  Since pools are keyed by [db-id, details-hash], we need to iterate through
  all cache entries and count those matching the db-id."
  [db-id]
  (let [cache ^Cache (#'sql-jdbc.conn/swapped-connection-pools)]
    (count (filter (fn [[cached-db-id _details-hash]]
                     (= cached-db-id db-id))
                   (keys (.asMap cache))))))

(defn- swap-cache-key
  "Helper to compute the cache key for a swapped pool, matching the implementation in connection.clj.
  Takes a db map (with :id, :engine, :details) and returns [db-id, jdbc-spec-hash, worktree-id, pool-type], the last
  two nil for a pool that no remote sync worktree's workspace login uses."
  [db]
  [(:id db) (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database db)) nil nil])

(deftest with-swapped-connection-details-test
  (testing "Swap connection details temporarily"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db    (mt/db)
            db-id (u/the-id db)]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (let [original-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
          (testing "Swap map is merged into details when creating connection"
            (driver.w/with-swapped-connection-details db-id {:test-swap true}
              (testing "spec is swapped"
                (is (not= original-spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))))
              (testing "Pool was created with swap in swapped pools cache"
                (is (= 1 (count-swapped-pools-for-db db-id)))))))
        (testing "Connection works normally outside swap scope"
          (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
          (let [spec (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
            (is (some? spec))))))))

(deftest different-swap-details-get-separate-pools-test
  (testing "Different swap details for the same database get separate pools, identical details share pools"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db    (mt/db)
            db-id (u/the-id db)]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (let [pool-a-1 (atom nil)
              pool-b   (atom nil)
              pool-a-2 (atom nil)]
          (testing "User A swaps with their credentials"
            (driver.w/with-swapped-connection-details db-id {:user "user-a" :password "pass-a" :log-level 100}
              (reset! pool-a-1 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
              (is (= 1 (count-swapped-pools-for-db db-id)) "First swap creates one pool")))
          (testing "User B swaps with different credentials"
            (driver.w/with-swapped-connection-details db-id {:user "user-b" :password "pass-b" :log-level 99}
              (reset! pool-b (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
              (is (= 2 (count-swapped-pools-for-db db-id)) "Different swap details create a second pool")
              (is (not (identical? @pool-a-1 @pool-b)) "Different swap details return different pool instances")))
          (testing "User A returns - should reuse their original pool (still in cache due to TTL)"
            (driver.w/with-swapped-connection-details db-id {:user "user-a" :password "pass-a" :log-level 100}
              (reset! pool-a-2 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
              (is (= 2 (count-swapped-pools-for-db db-id)) "Identical swap details reuse existing pool")
              (is (identical? @pool-a-1 @pool-a-2) "Identical swap details return the same pool instance"))))))))

(deftest with-swapped-connection-details-nested-test
  (testing "Nested swaps for the same database throw an exception"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db    (mt/db)
            db-id (u/the-id db)]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (driver.w/with-swapped-connection-details db-id {:outer-swap true}
          (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))
          (testing "Attempting nested swap for same database throws"
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Nested connection detail swaps are not supported"
                 (driver.w/with-swapped-connection-details db-id {:inner-swap true}
                   (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))))))))))
  (testing "Different databases can have concurrent swaps"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db-1    (mt/db)
            db-1-id (u/the-id db-1)]
        ;; We can only test this with one db in most test setups, but the code path works
        (driver.w/with-swapped-connection-details db-1-id {:swap-1 true}
          ;; This would work for a different db-id
          (is (some? (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db-1)))))))))

(deftest invalidate-pool-clears-both-canonical-and-swapped-test
  (testing "invalidate-pool-for-db! clears canonical pools (default and write) and swapped pools"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db                (mt/db)
            db-id             (u/the-id db)
            default-cache-key [db-id :default]
            write-cache-key   [db-id :write-data]]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        ;; Create default canonical pool
        (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))
        (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key)
            "default canonical pool exists")
        ;; Insert a fake write pool entry to verify it gets cleared.
        ;; Needs :datasource so destroy-pool! can handle it.
        (let [fake-ds (DataSources/pooledDataSource
                       (DataSources/unpooledDataSource "jdbc:h2:mem:fake_write_pool"))]
          (#'sql-jdbc.conn/swap-pools-state! assoc-in [:pools write-cache-key] {:datasource fake-ds}))
        (is (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key)
            "write canonical pool exists")
        ;; Create swapped pool (for default connection type)
        (driver.w/with-swapped-connection-details db-id {:test-swap true}
          (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
        (is (= 1 (count-swapped-pools-for-db db-id))
            "swapped pool exists")
        ;; Now invalidate - should clear all pools
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (testing "Default canonical pool is cleared"
          (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) default-cache-key))))
        (testing "Write canonical pool is cleared"
          (is (not (contains? (#'sql-jdbc.conn/pool-cache-key->connection-pool) write-cache-key))))
        (testing "Swapped pool is cleared"
          (is (= 0 (count-swapped-pools-for-db db-id))))))))

(deftest swapped-pool-recreated-when-expired-test
  (testing "Swapped pools are recreated when password expires"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db           (mt/db)
            db-id        (u/the-id db)
            swap-details {:test-swap true}
            create-count (atom 0)]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (mt/with-dynamic-fn-redefs [sql-jdbc.conn/create-pool! (let [original (dynamic-redefs/original-fn #'sql-jdbc.conn/create-pool!)]
                                                                 (fn [db & more]
                                                                   (swap! create-count inc)
                                                                   (apply original db more)))]
          (driver.w/with-swapped-connection-details db-id swap-details
            ;; First call creates a pool
            (let [pool-1 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
              (is (= 1 @create-count))
              (is (some? pool-1))
              ;; Simulate password expiration by modifying the cached pool
              ;; Cache key is [db-id, jdbc-spec-hash-of-swapped-db]
              (let [cache             ^Cache (#'sql-jdbc.conn/swapped-connection-pools)
                    swapped-db        (update db :details merge swap-details)
                    cache-key         (swap-cache-key swapped-db)
                    ;; Use a fixed past timestamp (year 2020) to simulate expired password
                    expired-timestamp 1577836800000]
                (.put cache cache-key (assoc pool-1 :password-expiry-timestamp expired-timestamp)))
              ;; Next call should detect invalid pool and recreate
              (let [pool-2 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
                (is (= 2 @create-count) "Pool should have been recreated due to expired password")
                (is (some? pool-2))
                (is (not (identical? pool-1 pool-2)) "Should be a different pool instance")))))))))

(deftest swapped-pool-recreated-when-tunnel-closed-test
  (testing "Swapped pools are recreated when SSH tunnel is closed"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db           (mt/db)
            db-id        (u/the-id db)
            swap-details {:test-swap true}
            create-count (atom 0)]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (mt/with-dynamic-fn-redefs [sql-jdbc.conn/create-pool! (let [original (dynamic-redefs/original-fn #'sql-jdbc.conn/create-pool!)]
                                                                 (fn [db & more]
                                                                   (swap! create-count inc)
                                                                   (apply original db more)))]
          (driver.w/with-swapped-connection-details db-id swap-details
            ;; First call creates a pool
            (let [pool-1 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
              (is (= 1 @create-count))
              (is (some? pool-1))
              ;; Simulate closed tunnel by modifying the cached pool
              ;; We add a tunnel-session that reports as closed
              ;; Cache key is [db-id, jdbc-spec-hash-of-swapped-db]
              (let [cache      ^Cache (#'sql-jdbc.conn/swapped-connection-pools)
                    swapped-db (update db :details merge swap-details)
                    cache-key  (swap-cache-key swapped-db)]
                (.put cache cache-key (assoc pool-1 :tunnel-session :mock-closed-session)))
              ;; Mock ssh-tunnel-open? to return false for our mock session
              (mt/with-dynamic-fn-redefs [ssh/ssh-tunnel-open? (fn [pool-spec]
                                                                 (not= :mock-closed-session (:tunnel-session pool-spec)))]
                ;; Next call should detect invalid pool and recreate
                (let [pool-2 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
                  (is (= 2 @create-count) "Pool should have been recreated due to closed tunnel")
                  (is (some? pool-2))
                  (is (not (identical? pool-1 pool-2)) "Should be a different pool instance"))))))))))

(deftest swapped-pool-reused-when-valid-test
  (testing "Valid swapped pools are reused without recreation"
    (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
      (let [db           (mt/db)
            db-id        (u/the-id db)
            create-count (atom 0)]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (mt/with-dynamic-fn-redefs [sql-jdbc.conn/create-pool! (let [original (dynamic-redefs/original-fn #'sql-jdbc.conn/create-pool!)]
                                                                 (fn [db & more]
                                                                   (swap! create-count inc)
                                                                   (apply original db more)))]
          (driver.w/with-swapped-connection-details db-id {:test-swap true}
            ;; First call creates a pool
            (let [pool-1 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
              (is (= 1 @create-count))
              (is (some? pool-1))
              ;; Second call should reuse the same pool
              (let [pool-2 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
                (is (= 1 @create-count) "Pool should be reused, not recreated")
                (is (identical? pool-1 pool-2) "Should be the same pool instance")))))))))

(deftest ^:parallel default-ssh-tunnel-target-port-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc :+fns [connection-test/has-default-port?]})
    (is (integer? (#'sql-jdbc.conn/default-ssh-tunnel-target-port driver/*driver*))))
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc :-fns [connection-test/has-default-port?]})
    (is (nil? (#'sql-jdbc.conn/default-ssh-tunnel-target-port driver/*driver*)))))

(defn- recording-destroy-pool!
  "A [[sql-jdbc.conn/destroy-pool!]] that records each pool spec in the atom `destroyed`, then destroys it."
  [destroyed]
  (let [original (dynamic-redefs/original-fn #'sql-jdbc.conn/destroy-pool!)]
    (fn [id spec]
      (swap! destroyed conj spec)
      (original id spec))))

(deftest ^:synchronized stopping-the-pools-destroys-swapped-pools-test
  (mt/test-driver :h2
    (testing "a stop closes the swapped pools along with the canonical ones"
      (let [db        (mt/db)
            destroyed (atom [])
            pools     @#'sql-jdbc.conn/pools-component]
        (sql-jdbc.conn/invalidate-pool-for-db! (u/the-id db))
        (let [pool-spec (driver.w/with-swapped-connection-details (u/the-id db) {:test-swap true}
                          (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
              cache     ^Cache (#'sql-jdbc.conn/swapped-connection-pools)]
          (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (recording-destroy-pool! destroyed)]
            (system/stop! pools))
          (is (= {:destroyed?  true
                  :cache-size  0
                  :pools-state nil}
                 {:destroyed?  (boolean (some #(identical? pool-spec %) @destroyed))
                  :cache-size  (.size cache)
                  :pools-state @pools})))))))

(deftest ^:synchronized swapped-pool-made-as-the-pools-stop-is-remade-test
  (mt/test-driver :h2
    (testing "a swapped pool made in a cache that a stop took out of the state is closed, and one made in the live cache"
      (let [db        (mt/db)
            db-id     (u/the-id db)
            destroyed (atom [])
            created   (atom [])
            create    (dynamic-redefs/original-fn #'sql-jdbc.conn/create-pool!)]
        (sql-jdbc.conn/invalidate-pool-for-db! db-id)
        (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (recording-destroy-pool! destroyed)
                                    sql-jdbc.conn/create-pool!  (fn [database & more]
                                                                  ;; the first pool is made as a stop runs
                                                                  (when (empty? @created)
                                                                    (system/stop! @#'sql-jdbc.conn/pools-component))
                                                                  (u/prog1 (apply create database more)
                                                                    (swap! created conj <>)))]
          (let [pool-spec (driver.w/with-swapped-connection-details db-id {:test-swap true}
                            (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
                [first-pool second-pool] @created]
            (try
              (is (= {:pools-made           2
                      :returned-second?     true
                      :first-destroyed?     true
                      :second-in-live-cache 1}
                     {:pools-made           (count @created)
                      :returned-second?     (identical? second-pool pool-spec)
                      :first-destroyed?     (boolean (some #(identical? first-pool %) @destroyed))
                      :second-in-live-cache (count-swapped-pools-for-db db-id)}))
              (finally
                (sql-jdbc.conn/invalidate-pool-for-db! db-id)))))))))

(deftest pool-spec-leaves-out-the-database-test
  (mt/test-driver :h2
    (testing "the spec of a new pool carries nothing from the database it connects to beyond its connection"
      (let [database (driver.u/ensure-lib-database (t2/instance :model/Database {:id      Integer/MAX_VALUE
                                                                                 :engine  :h2
                                                                                 :name    "pool-spec-sentinel-name"
                                                                                 :details {:db "mem:pool_spec_test"}}))
            spec     (#'sql-jdbc.conn/create-pool! database)]
        (try
          (is (not (str/includes? (pr-str spec) "pool-spec-sentinel-name")))
          (finally
            (#'sql-jdbc.conn/destroy-pool! Integer/MAX_VALUE spec)))))))
