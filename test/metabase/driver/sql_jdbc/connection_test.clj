(ns ^:mb/driver-tests metabase.driver.sql-jdbc.connection-test
  {:clj-kondo/config '{:linters
                       ;; allowing this for now since we sorta need to put real DBs in the app DB to test the DB ID
                       ;; -> connection pool stuff
                       {:discouraged-var {metabase.test/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sql-jdbc.connection-test]}
                                                   metabase.test.data/run-mbql-query {:namespaces [metabase.driver.sql-jdbc.connection-test]}}}}}}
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
   [metabase.driver.connection.operator-supplied :as driver.operator-supplied]
   [metabase.driver.connection.workspaces :as driver.w]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel :as ssh]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel-test :as ssh-test]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.util :as driver.u]
   [metabase.global-system.system :as system]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data :as data]
   [metabase.test.data.interface :as tx]
   [metabase.test.fixtures :as fixtures]
   [metabase.test.util :as tu]
   [metabase.test.util.dynamic-redefs :as dynamic-redefs]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [metabase.util.log :as log]
   [next.jdbc :as next.jdbc]
   [toucan2.core :as t2])
  (:import
   (com.google.common.cache Cache)
   (com.mchange.v2.c3p0 C3P0ProxyConnection ComboPooledDataSource DataSources)
   (java.sql DriverManager)
   (org.apache.sshd.client SshClient)
   (org.h2.tools Server)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db) ssh-test/do-with-mock-servers)

(defn- cached-hash
  "The details hash recorded for the open pool under `cache-key`."
  [cache-key]
  (get-in (#'sql-jdbc.conn/pools-state) [:hashes cache-key]))

;;; this is mostly testing [[h2/*allow-testing-h2-connections*]] so it's ok to hardcode driver names below. [kondo-keep]
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest ^:parallel can-connect-with-details?-test
  (testing "Should not be able to connect without setting h2/*allow-testing-h2-connections*"
    (is (not (driver.u/can-connect-with-details? :h2 (:details (data/db))))))
  (binding [driver.settings/*allow-testing-h2-connections* true]
    (is (driver.u/can-connect-with-details? :h2 (:details (data/db))))
    (testing "Lie and say Test DB is Postgres. `can-connect?` should fail"
      (is (not (driver.u/can-connect-with-details? :postgres (:details (data/db))))))
    (testing "Random made-up DBs should fail"
      (is (not (driver.u/can-connect-with-details? :postgres {:host   "localhost"
                                                              :port   5432
                                                              :dbname "ABCDEFGHIJKLMNOP"
                                                              :user   "rasta"}))))
    (testing "Things that you can connect to, but are not DBs, should fail"
      (is (not (driver.u/can-connect-with-details? :postgres {:host "google.com", :port 80}))))))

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

(deftest disallowed-connection-parameters-not-checked-for-config-file-databases-test
  ;; a Database whose details were written from the config file carries what whoever runs Metabase put there; only
  ;; what anything else changes is checked
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc})
    (let [id           (dec Integer/MAX_VALUE)
          config-file  {:host "db.example.com" :port 5432 :dbname "db" :additional-options "socketFactory=a.b.C"}
          create-pool! (fn [details]
                         (let [pool (#'sql-jdbc.conn/create-pool!
                                     (driver.u/ensure-lib-database (t2/instance :model/Database {:id      id
                                                                                                 :engine  driver/*driver*
                                                                                                 :details details})))]
                           (some-> (:datasource pool) DataSources/destroy)
                           pool))]
      ;; the spec is built after both checks, and drivers refuse these details there for reasons of their own (Oracle
      ;; wants a SID, SQLite a file...), so stand in an H2 one. `with-redefs`: it's a multimethod
      (with-redefs [sql-jdbc.conn/connection-details->spec (constantly {:classname   "org.h2.Driver"
                                                                        :subprotocol "h2"
                                                                        :subname     "mem:operator-supplied-test"})]
        (try
          (driver.operator-supplied/mark-operator-supplied-database! id config-file)
          (testing "the details the config file wrote are not checked"
            (is (some? (:datasource (create-pool! config-file)))))
          (testing "what a workspace swap or write/admin overlay changes on top of them is checked, but not the rest"
            (driver.conn/with-swapped-connection-details id {:user "workspace-user"}
              (is (some? (:datasource (create-pool! config-file)))))
            (driver.conn/with-swapped-connection-details id {:sslfactory "a.b.C"}
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dangerous" (create-pool! config-file))))
            (driver.conn/with-swapped-connection-details id {:additional-options "socketFactory=x.y.Z"}
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dangerous" (create-pool! config-file)))))
          (testing "details edited since -- here an auth provider whose response sets a disallowed parameter -- are"
            (mt/with-dynamic-fn-redefs [auth-provider/fetch-auth (constantly {:sslfactory "a.b.C"})]
              (is (thrown-with-msg?
                   clojure.lang.ExceptionInfo #"dangerous"
                   (create-pool! (-> config-file
                                     (dissoc :additional-options)
                                     (assoc :use-auth-provider true
                                            :auth-provider     "http"
                                            :http-auth-url     "https://auth.example.com/token")))))))
          (testing "an auth provider the config file named is the operator's too"
            (mt/with-dynamic-fn-redefs [auth-provider/fetch-auth (constantly {:sslfactory "a.b.C"})]
              (let [with-auth (assoc config-file
                                     :use-auth-provider true
                                     :auth-provider     "http"
                                     :http-auth-url     "https://auth.example.com/token")]
                (driver.operator-supplied/mark-operator-supplied-database! id with-auth)
                (is (some? (:datasource (create-pool! with-auth)))))))
          (finally
            (driver.operator-supplied/unmark-operator-supplied-databases! [id])))
        (testing "once unmarked, the parameter is refused again"
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"dangerous" (create-pool! config-file))))))))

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

(deftest ^:parallel c3p0-pool-type-suffix-covers-every-non-default-type-test
  (testing "every non-default connection type has a pool-name suffix, or two of its pools would share a metrics label"
    (is (= (disj (set driver.conn/connection-types) :default)
           (set (keys @#'sql-jdbc.conn/pool-type->name-suffix))))))

(deftest c3p0-datasource-name-pool-type-suffix-test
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

;;; Postgres-specific, so ok to hardcode driver names below.
;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest connection-pool-invalidated-on-details-change-postgres-secrets-are-stable-test
  (testing "postgres secrets are stable (#23034)"
    (mt/with-temp [:model/Secret secret {:name       "file based secret"
                                         :kind       :perm-cert
                                         :source     nil
                                         :value      (.getBytes "super secret")
                                         :creator_id (mt/user->id :crowberto)}]
      (let [db {:lib/type :metadata/database
                :id       1
                :engine   :postgres
                :details  {:ssl                      true
                           :ssl-mode                 "verify-ca"
                           :ssl-root-cert-options    "uploaded"
                           :ssl-root-cert-creator-id (mt/user->id :crowberto)
                           :ssl-root-cert-source     nil
                           :ssl-root-cert-id         (:id secret)
                           :ssl-root-cert-created-at "2022-07-25T15:57:51.556-05:00"}}]
        (is (instance? java.io.File
                       (:sslrootcert (#'sql-jdbc.conn/connection-details->spec :postgres
                                                                               (:details db))))
            "Secrets not loaded for db connections")
        (is (= (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database db))
               (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database db)))
            "Same db produced different hashes due to secrets")))))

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

(deftest is-audit-dev-routing-requires-dev-mode-test
  (testing "a user-supplied :is-audit-dev detail only routes to the app DB under analytics-dev-mode"
    (mt/with-temp [:model/Database db {:engine :h2 :details {:is-audit-dev true}
                                       :is_audit false}]
      (let [routes-to-app-db? (fn []
                                (= {:datasource (mdb/data-source)}
                                   (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database (:id db)))))]
        (testing "dev mode off: reaching the connection layer with an :is-audit-dev db is an invariant violation, so
                  it throws rather than silently building a connection against the wrong host"
          (mt/with-temporary-setting-values [analytics-dev-mode false]
            (is (thrown-with-msg?
                 clojure.lang.ExceptionInfo
                 #"Cannot open a connection for an analytics-dev database"
                 (routes-to-app-db?)))))
        (testing "dev mode on: the flag is honored (the legitimate local-dev path still works)"
          (mt/with-temporary-setting-values [analytics-dev-mode true]
            (is (routes-to-app-db?))))))))

(deftest ^:parallel include-unreturned-connection-timeout-test
  (testing "We should be setting unreturnedConnectionTimeout; it should be the same as the query timeout (#33646)"
    (is (=? {"unreturnedConnectionTimeout" integer?}
            (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (lib.metadata/database (mt/metadata-provider)))))))

(deftest unreturned-connection-timeout-test
  (testing "We should be able to set jdbc-data-warehouse-unreturned-connection-timeout-seconds via env var (#33646)"
    (mt/with-temp-env-var-value! [mb-jdbc-data-warehouse-unreturned-connection-timeout-seconds "20"]
      (is (= 20
             (sql-jdbc.conn/jdbc-data-warehouse-unreturned-connection-timeout-seconds))))))

(deftest ^:parallel include-checkout-timeout-test
  (testing "We should be setting checkoutTimeout so a saturated pool fails fast instead of queueing forever"
    (is (=? {"checkoutTimeout" integer?}
            (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (lib.metadata/database (mt/metadata-provider)))))))

(deftest checkout-timeout-env-var-test
  (testing "We should be able to set jdbc-data-warehouse-connection-pool-checkout-timeout-ms via env var"
    (mt/with-temp-env-var-value! [mb-jdbc-data-warehouse-connection-pool-checkout-timeout-ms "5000"]
      (is (= 5000
             (driver.settings/jdbc-data-warehouse-connection-pool-checkout-timeout-ms)))
      (is (= 5000
             (get (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (lib.metadata/database (mt/metadata-provider)))
                  "checkoutTimeout"))))))

(deftest max-pending-checkouts-env-var-test
  (testing "We should be able to set jdbc-data-warehouse-connection-pool-max-pending-checkouts via env var"
    (mt/with-temp-env-var-value! [mb-jdbc-data-warehouse-connection-pool-max-pending-checkouts "25"]
      (is (= 25
             (driver.settings/jdbc-data-warehouse-connection-pool-max-pending-checkouts))))))

(deftest ^:parallel include-debug-unreturned-connection-stack-traces-test
  (testing "We should be setting debugUnreturnedConnectionStackTraces (#47981)"
    (is (=? {"debugUnreturnedConnectionStackTraces" boolean?}
            (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (lib.metadata/database (mt/metadata-provider)))))))

(deftest debug-unreturned-connection-stack-traces-test
  (testing "We should be able to set jdbc-data-warehouse-debug-unreturned-connection-stack-traces via env var (#47981)"
    (doseq [setting [true false]]
      (mt/with-temp-env-var-value! [mb-jdbc-data-warehouse-debug-unreturned-connection-stack-traces (str setting)]
        (is (= setting
               (sql-jdbc.conn/jdbc-data-warehouse-debug-unreturned-connection-stack-traces))
            (str "setting=" setting))))))

(deftest debug-unreturned-connection-stack-traces-misconfigured-c3p0-log-warning-test
  (testing "We should log a warning if debug stack traces are enabled but c3p0 INFO logs are not (#47981)\n"
    ;; kondo thinks the c3p0-log-level binding is unused
    #_{:clj-kondo/ignore [:unused-binding]}
    (letfn [(warning-found? [warnings]
              (boolean (some #(str/includes?
                               (:message %)
                               "You must raise the log level for com.mchange to INFO")
                             warnings)))
            (warnings-logged? [c3p0-log-level setting warning-expected?]
              (mt/with-temp-env-var-value! [mb-jdbc-data-warehouse-debug-unreturned-connection-stack-traces setting]
                (mt/with-log-level [com.mchange c3p0-log-level]
                  (mt/with-log-messages-for-level [warnings :warn]
                    (and (= setting
                            (get (sql-jdbc.conn/data-warehouse-connection-pool-properties :h2 (lib.metadata/database (mt/metadata-provider)))
                                 "debugUnreturnedConnectionStackTraces"))
                         (= warning-expected? (warning-found? (warnings))))))))]
      (are [c3p0-log-level setting warning-expected?] (warnings-logged? c3p0-log-level setting warning-expected?)
        :error true  true
        :error false false
        :info  true  false
        :info  false false))))

(defn- init-h2-tcp-server [port]
  (let [args   ["-tcp" "-tcpPort", (str port), "-tcpAllowOthers" "-tcpDaemon"]
        server (Server/createTcpServer (into-array args))]
    (doto server (.start))))

(defmethod driver/database-supports? [:sql-jdbc ::regular-connection-pooling]
  [& _args]
  true)

(defmethod driver/database-supports? [:hive-like ::regular-connection-pooling]
  [& _args]
  false)

(deftest test-bad-connection-detail-acquisition
  (mt/test-drivers (mt/normal-drivers-with-feature ::regular-connection-pooling)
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
(deftest test-aws-iam-auth-provider-connection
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

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest ^:parallel test-aws-iam-requires-ssl
  (testing "AWS IAM authentication requires SSL to be enabled"
    (testing "Postgres throws error when SSL is disabled"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"You must enable SSL in order to use AWS IAM authentication"
           (sql-jdbc.conn/connection-details->spec :postgres
                                                   {:host "localhost"
                                                    :port 5432
                                                    :user "cam"
                                                    :auth-provider :aws-iam
                                                    :ssl false
                                                    :db "metabase"}))))
    (testing "MySQL throws error when SSL is disabled"
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"You must enable SSL in order to use AWS IAM authentication"
           (sql-jdbc.conn/connection-details->spec :mysql
                                                   {:host "localhost"
                                                    :port 3306
                                                    :user "root"
                                                    :auth-provider :aws-iam
                                                    :ssl false
                                                    :db "metabase"})))
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"sslMode must be VERIFY_CA in order to use AWS IAM authentication"
           (sql-jdbc.conn/connection-details->spec :mysql
                                                   {:host "localhost"
                                                    :port 3306
                                                    :user "root"
                                                    :auth-provider :aws-iam
                                                    :ssl true
                                                    :additional-options "sslMode=require"
                                                    :db "metabase"}))))))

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

;; H2 only tunnels a `tcp://` connection that already has an open tunnel, so this driver opens one the way every other
;; JDBC driver does
(driver/register! ::tunneled-h2, :parent :h2)

(defmethod driver/incorporate-ssh-tunnel-details ::tunneled-h2
  [driver details]
  ((get-method driver/incorporate-ssh-tunnel-details :sql-jdbc) driver details))

(deftest ^:synchronized destroy-pool-stops-dedicated-ssh-client-test
  (testing "destroying a pool stops the SSH client made for its tunnel's known hosts"
    (let [port        ssh-test/ssh-mock-server-with-password-port
          known-hosts (#'ssh-test/server-known-hosts-line (#'ssh-test/get-server-by-port port) "127.0.0.1" port)
          clients     (atom [])
          original    (mt/original-fn #'ssh/include-ssh-tunnel!)]
      (mt/with-temp [:model/Database database {:engine  ::tunneled-h2
                                               :details {:db                 "mem:destroy_pool_ssh_client_test"
                                                         :host               "127.0.0.1"
                                                         :port               9092
                                                         :tunnel-enabled     true
                                                         :tunnel-host        "127.0.0.1"
                                                         :tunnel-port        port
                                                         :tunnel-auth-option "password"
                                                         :tunnel-user        ssh-test/ssh-username
                                                         :tunnel-pass        ssh-test/ssh-password
                                                         :tunnel-known-hosts known-hosts}}]
        (mt/with-dynamic-fn-redefs [ssh/include-ssh-tunnel! (fn [details]
                                                              (u/prog1 (original details)
                                                                (swap! clients conj (:tunnel-client <>))))]
          (let [pool-spec (#'sql-jdbc.conn/create-pool! (driver.u/ensure-lib-database database))]
            (try
              (is (=? [#(SshClient/.isStarted %)] @clients))
              (#'sql-jdbc.conn/destroy-pool! (:id database) pool-spec)
              (is (=? [#(not (SshClient/.isStarted %))] @clients))
              (finally
                (run! SshClient/.stop @clients)))))))))

(deftest test-ssh-tunnel-connection-h2
  (testing (str "We need a customized version of this test for H2, because H2 requires bringing up its TCP server to tunnel into. "
                "It will bring up a new H2 TCP server, pointing to an existing DB file (stored in source control, called 'tiny-db', "
                "with a single table called 'my_tbl' and a GUEST user with password 'guest'); it will then use an SSH tunnel over "
                "localhost to connect to this H2 server's TCP port to execute native queries against that table.")
    (mt/with-driver :h2
      (testing "ssh tunnel is established"
        (let [h2-port (tu/find-free-port)
              server  (init-h2-tcp-server h2-port)
              ;; Use ACCESS_MODE_DATA=r to avoid updating the DB file
              uri     (format "tcp://localhost:%d/./test_resources/ssh/tiny-db;USER=GUEST;PASSWORD=guest;ACCESS_MODE_DATA=r" h2-port)
              h2-db   {:port               h2-port
                       :host               "localhost"
                       :db                 uri
                       :tunnel-enabled     true
                       :tunnel-host        "localhost"
                       :tunnel-auth-option "password"
                       :tunnel-port        ssh-test/ssh-mock-server-with-password-port
                       :tunnel-user        ssh-test/ssh-username
                       :tunnel-pass        ssh-test/ssh-password}]
          (try
            (mt/with-temp [:model/Database db {:engine :h2, :details h2-db}]
              (mt/with-db db
                (sync/sync-database! (:id db))
                (is (=? {:cols [{:base_type    :type/Text
                                 :effective_type :type/Text
                                 :display_name "COL1"
                                 :field_ref    [:field "COL1" {:base-type :type/Text}]
                                 :name         "COL1"
                                 :source       :native}
                                {:base_type    :type/Decimal
                                 :effective_type :type/Decimal
                                 :display_name "COL2"
                                 :field_ref    [:field "COL2" {:base-type :type/Decimal}]
                                 :name         "COL2"
                                 :source       :native}]
                         :rows [["First Row"  19.10M]
                                ["Second Row" 100.40M]
                                ["Third Row"  91884.10M]]}
                        (-> {:query "SELECT col1, col2 FROM my_tbl;"}
                            (mt/native-query)
                            (qp/process-query)
                            (qp.test-util/rows-and-cols))))))
            (finally (.stop ^Server server))))))))

(deftest test-ssh-tunnel-reconnection-h2
  (testing (str "We need a customized version of this test for H2, because H2 requires bringing up its TCP server to tunnel into. "
                "It will bring up a new H2 TCP server, pointing to an existing DB file (stored in source control, called 'tiny-db', "
                "with a single table called 'my_tbl' and a GUEST user with password 'guest'); it will then use an SSH tunnel over "
                "localhost to connect to this H2 server's TCP port to execute native queries against that table.")
    (mt/with-driver :h2
      (testing "ssh tunnel is reestablished if it becomes closed, so subsequent queries still succeed (H2 version)"
        (let [h2-port (tu/find-free-port)
              server  (init-h2-tcp-server h2-port)
              ;; Use ACCESS_MODE_DATA=r to avoid updating the DB file
              uri     (format "tcp://localhost:%d/./test_resources/ssh/tiny-db;USER=GUEST;PASSWORD=guest;ACCESS_MODE_DATA=r" h2-port)
              h2-db   {:port               h2-port
                       :host               "localhost"
                       :db                 uri
                       :tunnel-enabled     true
                       :tunnel-host        "localhost"
                       :tunnel-auth-option "password"
                       :tunnel-port        ssh-test/ssh-mock-server-with-password-port
                       :tunnel-user        ssh-test/ssh-username
                       :tunnel-pass        ssh-test/ssh-password}]
          (try
            (mt/with-temp [:model/Database db {:engine :h2, :details h2-db}]
              (mt/with-db db
                (sync/sync-database! (:id db))
                (letfn [(check-data [] (is (=? {:cols [{:base_type    :type/Text
                                                        :effective_type :type/Text
                                                        :display_name "COL1"
                                                        :field_ref    [:field "COL1" {:base-type :type/Text}]
                                                        :name         "COL1"
                                                        :source       :native}
                                                       {:base_type    :type/Decimal
                                                        :effective_type :type/Decimal
                                                        :display_name "COL2"
                                                        :field_ref    [:field "COL2" {:base-type :type/Decimal}]
                                                        :name         "COL2"
                                                        :source       :native}]
                                                :rows [["First Row"  19.10M]
                                                       ["Second Row" 100.40M]
                                                       ["Third Row"  91884.10M]]}
                                               (-> {:query "SELECT col1, col2 FROM my_tbl;"}
                                                   (mt/native-query)
                                                   (qp/process-query)
                                                   (qp.test-util/rows-and-cols)))))]
                  ;; check that some data can be queried
                  (check-data)
                  ;; kill the ssh tunnel; fortunately, we have an existing function that can do that
                  (ssh/close-tunnel! (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db)))
                  ;; check the query again; the tunnel should have been reestablished
                  (check-data))))
            (finally (.stop ^Server server))))))))

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest postgres-aws-iam-can-connect
  (if (config/config-bool :mb-postgres-aws-iam-test)
    (let [host   (config/config-str :mb-postgres-aws-iam-test-host)
          port   (config/config-int :mb-postgres-aws-iam-test-port)
          user   (config/config-str :mb-postgres-aws-iam-test-user)
          dbname (config/config-str :mb-postgres-aws-iam-test-dbname)]
      (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
        (testing "Connection details are configured"
          (is (string? host))
          (is (string? user))
          (is (int? port))
          (is (string? dbname)))
        (mt/with-temporary-setting-values [db-connection-timeout-ms 10000]
          (is
           (driver.u/can-connect-with-details? :postgres {:host   host
                                                          :port   port
                                                          :dbname dbname
                                                          :user   user
                                                          :use-auth-provider true
                                                          :auth-provider :aws-iam
                                                          :ssl true})))))
    (log/info "Skipping test: MB_POSTGRES_AWS_IAM_TEST not set")))

;; [kondo-keep] suppresses a warning :redundant-ignore can't see; --audit rechecks
#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest mysql-aws-iam-can-connect
  (if (config/config-bool :mb-mysql-aws-iam-test)
    (let [host   (config/config-str :mb-mysql-aws-iam-test-host)
          port   (config/config-int :mb-mysql-aws-iam-test-port)
          user   (config/config-str :mb-mysql-aws-iam-test-user)
          dbname (config/config-str :mb-mysql-aws-iam-test-dbname)
          ssl-cert (config/config-str :mb-mysql-aws-iam-test-ssl-cert)]
      (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
        (testing "Connection details are configured"
          (is (string? host))
          (is (string? user))
          (is (int? port))
          (is (string? dbname))
          (is (string? ssl-cert)))
        (mt/with-temporary-setting-values [db-connection-timeout-ms 10000]
          (is
           (driver.u/can-connect-with-details? :mysql {:host   host
                                                       :port   port
                                                       :dbname dbname
                                                       :user   user
                                                       :additional-options (if (= ssl-cert "trust")
                                                                             "trustServerCertificate=true"
                                                                             (str "serverSslCert=" ssl-cert))
                                                       :use-auth-provider true
                                                       :auth-provider :aws-iam
                                                       :ssl true})))))
    (log/info "Skipping test: MB_MYSQL_AWS_IAM_TEST not set")))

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
  Takes a db map (with :id, :engine, :details) and returns [db-id, jdbc-spec-hash]."
  [db]
  [(:id db) (#'sql-jdbc.conn/jdbc-spec-hash (driver.u/ensure-lib-database db))])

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
                                                                 (fn [db]
                                                                   (swap! create-count inc)
                                                                   (original db)))]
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
                                                                 (fn [db]
                                                                   (swap! create-count inc)
                                                                   (original db)))]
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
                                                                 (fn [db]
                                                                   (swap! create-count inc)
                                                                   (original db)))]
          (driver.w/with-swapped-connection-details db-id {:test-swap true}
            ;; First call creates a pool
            (let [pool-1 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
              (is (= 1 @create-count))
              (is (some? pool-1))
              ;; Second call should reuse the same pool
              (let [pool-2 (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))]
                (is (= 1 @create-count) "Pool should be reused, not recreated")
                (is (identical? pool-1 pool-2) "Should be the same pool instance")))))))))

(defmulti has-default-port?
  "Whether a driver has a default port"
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod has-default-port? :default [_driver] true)

(doseq [driver [:h2 :athena :databricks :snowflake :sqlite :sqlserver]]
  (defmethod has-default-port? driver [_driver] false))

(deftest ^:parallel default-ssh-tunnel-target-port-test
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc :+fns [has-default-port?]})
    (is (integer? (#'sql-jdbc.conn/default-ssh-tunnel-target-port driver/*driver*))))
  (mt/test-drivers (mt/normal-driver-select {:+parent :sql-jdbc :-fns [has-default-port?]})
    (is (nil? (#'sql-jdbc.conn/default-ssh-tunnel-target-port driver/*driver*)))))

(def ^:private raw-connection-to-string-method
  (.getMethod Object "toString" (make-array Class 0)))

(defn- raw-connection-identity
  "Identify the physical Connection behind a c3p0 proxy, to tell a recycled connection from a freshly acquired one."
  [^C3P0ProxyConnection conn]
  (.rawConnectionOperation conn
                           raw-connection-to-string-method
                           C3P0ProxyConnection/RAW_CONNECTION
                           (make-array Object 0)))

(deftest discard-pooled-connection-test
  (testing "discarding destroys the physical Connection, so the pool acquires a fresh one rather than recycling it"
    (with-open [ds (doto (ComboPooledDataSource.)
                     (.setJdbcUrl "jdbc:h2:mem:discard-pooled-connection-test;DB_CLOSE_DELAY=-1")
                     (.setInitialPoolSize 1)
                     (.setMinPoolSize 1)
                     (.setMaxPoolSize 1))]
      (letfn [(checked-out-identity []
                (with-open [conn (.getConnection ds)]
                  (raw-connection-identity conn)))]
        (let [before (checked-out-identity)]
          (testing "a plain check-in/check-out cycle hands back the same physical Connection"
            (is (= before (checked-out-identity))))
          (with-open [conn (.getConnection ds)]
            (sql-jdbc.conn/discard-pooled-connection! conn))
          (testing "after discarding, the next checkout is a different physical Connection"
            (is (not= before (checked-out-identity)))))))))

(deftest discard-pooled-connection-leaves-unpooled-connection-alone-test
  (testing "a Connection with no pool behind it has no next query to poison, so it is left open"
    (with-open [conn (DriverManager/getConnection "jdbc:h2:mem:discard-unpooled-test;DB_CLOSE_DELAY=-1")]
      (sql-jdbc.conn/discard-pooled-connection! conn)
      (is (not (.isClosed conn))))))

(deftest without-pool-test
  (let [pool        (fn [token] {:datasource (reify com.mchange.v2.c3p0.PooledDataSource
                                               (getIdentityToken [_] token))})
        cache-key   [Integer/MAX_VALUE :default]
        old-pool    (pool "old-token")
        newer-pool  (pool "newer-token")
        state       {:pools     {cache-key old-pool}
                     :hashes    {cache-key 1}
                     :databases {"old-token" [:h2 {}], "newer-token" [:h2 {}]}}]
    (testing "removing the cached pool drops its cache entry, details hash and token together"
      (is (= {:pools {}, :hashes {}, :databases {"newer-token" [:h2 {}]}}
             (#'sql-jdbc.conn/without-pool state cache-key old-pool))))
    (testing "removing a pool another thread already replaced keeps the newer pool and its hash"
      (is (= {:pools     {cache-key newer-pool}
              :hashes    {cache-key 1}
              :databases {"newer-token" [:h2 {}]}}
             (#'sql-jdbc.conn/without-pool (assoc-in state [:pools cache-key] newer-pool) cache-key old-pool))))))

(deftest empty-pool-is-destroyed-once-test
  (testing "two failed checkouts that see the same empty pool destroy it once"
    (let [cache-key   [Integer/MAX_VALUE :default]
          data-source (reify com.mchange.v2.c3p0.PooledDataSource
                        (getIdentityToken [_] "empty-pool-token")
                        (getNumConnectionsDefaultUser [_] 0))
          pool-spec   {:datasource data-source}
          destroyed   (atom [])]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [_id spec] (swap! destroyed conj spec))]
        (try
          (#'sql-jdbc.conn/set-canonical-pool! cache-key 42 pool-spec {:id Integer/MAX_VALUE, :engine :h2})
          ;; both calls read the open pools before either removes the pool
          (let [snapshot (#'sql-jdbc.conn/pool-cache-key->connection-pool)]
            (mt/with-dynamic-fn-redefs [sql-jdbc.conn/pool-cache-key->connection-pool (constantly snapshot)]
              (sql-jdbc.conn/invalidate-empty-pool! data-source)
              (sql-jdbc.conn/invalidate-empty-pool! data-source)))
          (is (= [pool-spec] @destroyed))
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! Integer/MAX_VALUE)))))))

(deftest ^:synchronized no-write-lands-between-a-stop-and-the-next-start-test
  (testing "a stop that comes while a write is under way waits for it, so the write cannot leave an untracked state"
    (let [pools       @#'sql-jdbc.conn/pools-component
          pools-state (dynamic-redefs/original-fn #'sql-jdbc.conn/pools-state)
          stopped?    (promise)
          stopper     (Thread. ^Runnable #(deliver stopped? (system/stop! pools)))
          waited?     (atom false)]
      (#'sql-jdbc.conn/pools-state)
      (try
        (mt/with-dynamic-fn-redefs [sql-jdbc.conn/pools-state
                                    (fn []
                                      (u/prog1 (pools-state)
                                        ;; the write is under way here, so a stop on another thread has to wait for it
                                        (.start stopper)
                                        (reset! waited? (some? (u/poll {:thunk       #(.getState stopper)
                                                                        :done?       #{Thread$State/BLOCKED}
                                                                        :timeout-ms  5000
                                                                        :interval-ms 10})))))]
          (#'sql-jdbc.conn/swap-pools-state! assoc ::written true))
        (is (= {:stop-waited-for-the-write? true, :stopped? true, :pools nil}
               {:stop-waited-for-the-write? @waited?
                :stopped?                   (deref stopped? 5000 ::timed-out)
                :pools                      @pools}))
        (finally
          (.join stopper 5000))))))

(deftest ^:synchronized checkout-after-a-halt-test
  (testing "a checkout on a pool left over from a halt closes the connection and does not start the pools again"
    (let [pools  @#'sql-jdbc.conn/pools-component
          closed (atom false)
          conn   (reify java.sql.Connection
                   (close [_] (reset! closed true)))]
      (system/stop! pools)
      (.onCheckOut ^com.mchange.v2.c3p0.ConnectionCustomizer (#'sql-jdbc.conn/->WarehouseConnectionCustomizer)
                   conn "token-from-before-the-halt")
      (is (= {:closed? true, :error "This connection pool is closed.", :pools-state nil}
             {:closed?     @closed
              :error       (ex-message (sql-jdbc.conn/take-checkout-error!))
              :pools-state @pools})))))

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

(deftest ^:synchronized restarted-pools-get-a-fresh-swapped-cache-test
  (testing "the start after a stop makes a new, empty swapped-pool cache"
    (let [old-cache (#'sql-jdbc.conn/swapped-connection-pools)]
      (system/stop! @#'sql-jdbc.conn/pools-component)
      (let [new-cache ^Cache (#'sql-jdbc.conn/swapped-connection-pools)]
        (is (= {:same-cache? false, :size 0}
               {:same-cache? (identical? old-cache new-cache)
                :size        (.size new-cache)}))))))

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
                                    sql-jdbc.conn/create-pool!  (fn [database]
                                                                  ;; the first pool is made as a stop runs
                                                                  (when (empty? @created)
                                                                    (system/stop! @#'sql-jdbc.conn/pools-component))
                                                                  (u/prog1 (create database)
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

(deftest halting-closes-pools-test
  (testing "the stop the pools component registers for a halt destroys every open pool"
    (#'sql-jdbc.conn/pools-state)
    (let [destroyed (atom [])
          stop      (get-in @@#'system/started-components [::sql-jdbc.conn/pools :stop])]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [id spec] (swap! destroyed conj [id spec]))]
        (stop {:pools {[1 :default] ::pool-1, [2 :write] ::pool-2}}))
      (is (= #{[1 ::pool-1] [2 ::pool-2]}
             (set @destroyed))))))

(deftest pool-that-cannot-be-cached-is-destroyed-test
  (testing "a new pool that cannot be cached, as while the pools state is stopping, is destroyed and the error rethrown"
    (let [destroyed (atom [])]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/pools-state   (fn [] (throw (ex-info "Component is stopping" {})))
                                  sql-jdbc.conn/destroy-pool! (fn [id spec] (swap! destroyed conj [id spec]))]
        (is (= {:error     "Component is stopping"
                :destroyed [[Integer/MAX_VALUE ::new-pool]]}
               {:error     (try
                             (#'sql-jdbc.conn/set-canonical-pool! [Integer/MAX_VALUE :default] 42 ::new-pool
                                                                  {:id Integer/MAX_VALUE, :engine :h2})
                             nil
                             (catch clojure.lang.ExceptionInfo e
                               (ex-message e)))
                :destroyed @destroyed}))))))

(deftest failed-old-pool-teardown-keeps-the-new-pool-test
  (testing "when destroying the replaced pool throws, the new pool stays cached and is not destroyed"
    (let [cache-key [Integer/MAX_VALUE :default]
          database  {:id Integer/MAX_VALUE, :engine :h2}
          destroyed (atom [])]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [_id spec]
                                                                (when (= ::old-pool spec)
                                                                  (throw (ex-info "close failed" {})))
                                                                (swap! destroyed conj spec))]
        (try
          (#'sql-jdbc.conn/set-canonical-pool! cache-key 1 ::old-pool database)
          (is (= {:error "close failed", :cached ::new-pool, :destroyed []}
                 {:error     (try
                               (#'sql-jdbc.conn/set-canonical-pool! cache-key 2 ::new-pool database)
                               nil
                               (catch clojure.lang.ExceptionInfo e
                                 (ex-message e)))
                  :cached    (get-in (#'sql-jdbc.conn/pools-state) [:pools cache-key])
                  :destroyed @destroyed}))
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! Integer/MAX_VALUE)))))))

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

(deftest close-all-pools-survives-a-failed-close-test
  (testing "a pool that fails to close does not stop the rest, and the failure is reported once all are tried"
    (let [destroyed (atom [])
          state     {:pools {[1 :default] ::pool-1, [2 :default] ::pool-2}}]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [id spec]
                                                                (when (= 1 id)
                                                                  (throw (ex-info "close failed" {})))
                                                                (swap! destroyed conj [id spec]))]
        (is (= {:failed [1], :destroyed [[2 ::pool-2]]}
               {:failed    (try (#'sql-jdbc.conn/close-all-pools! state)
                                []
                                (catch clojure.lang.ExceptionInfo e
                                  (mapv first (:failures (ex-data e)))))
                :destroyed @destroyed}))))))

(deftest close-all-pools-reports-every-failed-close-test
  (testing "the first failed close is the cause, and each later one is attached to it as a suppressed exception"
    (let [state {:pools {[1 :default] ::pool-1, [2 :default] ::pool-2, [3 :default] ::pool-3}}]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [id _spec]
                                                                (throw (ex-info (str "close " id " failed") {})))]
        (let [cause (try (#'sql-jdbc.conn/close-all-pools! state)
                         nil
                         (catch clojure.lang.ExceptionInfo e
                           (ex-cause e)))]
          (is (= #{"close 1 failed" "close 2 failed" "close 3 failed"}
                 (into #{(ex-message cause)}
                       (map ex-message)
                       (.getSuppressed ^Throwable cause)))))))))

(deftest caching-a-pool-records-its-checkout-database-test
  (testing "the pool, its details hash and its checkout database are recorded in one write"
    (let [cache-key   [Integer/MAX_VALUE :default]
          data-source (reify com.mchange.v2.c3p0.PooledDataSource
                        (getIdentityToken [_] "cached-pool-token"))
          pool-spec   {:datasource data-source}
          database    {:id Integer/MAX_VALUE, :engine :h2}]
      (mt/with-dynamic-fn-redefs [sql-jdbc.conn/destroy-pool! (fn [_id _spec] nil)]
        (try
          (#'sql-jdbc.conn/set-canonical-pool! cache-key 42 pool-spec database)
          (is (=? {:pools     {cache-key pool-spec}
                   :hashes    {cache-key 42}
                   :databases {"cached-pool-token" [:h2 database]}}
                  (#'sql-jdbc.conn/pools-state)))
          (finally
            (sql-jdbc.conn/invalidate-pool-for-db! Integer/MAX_VALUE)))))))
