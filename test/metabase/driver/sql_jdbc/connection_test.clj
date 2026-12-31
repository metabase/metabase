(ns metabase.driver.sql-jdbc.connection-test
  {:clj-kondo/config '{:linters
                       ;; allowing this for now since we sorta need to put real DBs in the app DB to test the DB ID
                       ;; -> connection pool stuff
                       {:discouraged-var {metabase.test/with-temp {:level :off}}
                        :deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sql-jdbc.connection-test]}
                                                   metabase.test.data/run-mbql-query {:namespaces [metabase.driver.sql-jdbc.connection-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel :as ssh]
   [metabase.driver.sql-jdbc.connection.ssh-tunnel-test :as ssh-test]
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
   [metabase.util.log :as log])
  (:import
   (com.google.common.cache Cache)
   (com.mchange.v2.c3p0 C3P0ProxyConnection ComboPooledDataSource)
   (java.sql DriverManager)
   (org.apache.sshd.client SshClient)
   (org.h2.tools Server)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db) ssh-test/do-with-mock-servers)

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

(deftest ^:parallel c3p0-pool-type-suffix-covers-every-non-default-type-test
  (testing "every non-default connection type has a pool-name suffix, or two of its pools would share a metrics label"
    (is (= (disj (set driver.conn/connection-types) :default)
           (set (keys @#'sql-jdbc.conn/pool-type->name-suffix))))))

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
                                                    :use-auth-provider true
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
                                                    :use-auth-provider true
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
                                                    :use-auth-provider true
                                                    :auth-provider :aws-iam
                                                    :ssl true
                                                    :additional-options "sslMode=require"
                                                    :db "metabase"}))))))

#_{:clj-kondo/ignore [:metabase/disallow-hardcoded-driver-names-in-tests]}
(deftest ^:parallel test-aws-iam-ignored-when-auth-provider-disabled
  (testing "Switching from AWS IAM back to password auth ignores stale :auth-provider (#90733)"
    (doseq [use-auth-provider [false nil]]
      (testing (format "Postgres with :use-auth-provider %s" (pr-str use-auth-provider))
        (doseq [ssl? [true false]]
          (let [spec (sql-jdbc.conn/connection-details->spec
                      :postgres
                      {:host "localhost"
                       :port 5432
                       :user "cam"
                       :password "secret"
                       :use-auth-provider use-auth-provider
                       :auth-provider :aws-iam
                       :ssl ssl?
                       :dbname "metabase"})]
            (is (= "postgresql" (:subprotocol spec)))
            (is (= "org.postgresql.Driver" (:classname spec)))
            (is (nil? (:wrapperPlugins spec)))
            (is (not (contains? spec :auth-provider)))
            (is (not (contains? spec :use-auth-provider))))))
      (testing (format "MySQL with :use-auth-provider %s" (pr-str use-auth-provider))
        (doseq [ssl? [true false]]
          (let [spec (sql-jdbc.conn/connection-details->spec
                      :mysql
                      {:host "localhost"
                       :port 3306
                       :user "root"
                       :password "secret"
                       :use-auth-provider use-auth-provider
                       :auth-provider :aws-iam
                       :ssl ssl?
                       :dbname "metabase"})]
            (is (= "mysql" (:subprotocol spec)))
            (is (= "org.mariadb.jdbc.Driver" (:classname spec)))
            (is (nil? (:wrapperPlugins spec)))
            (is (not (contains? spec :auth-provider)))
            (is (not (contains? spec :use-auth-provider)))))))))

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

(defmulti has-default-port?
  "Whether a driver has a default port"
  {:arglists '([driver])}
  tx/dispatch-on-driver-with-test-extensions
  :hierarchy #'driver/hierarchy)

(defmethod has-default-port? :default [_driver] true)

(doseq [driver [:h2 :athena :databricks :snowflake :sqlite :sqlserver]]
  (defmethod has-default-port? driver [_driver] false))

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

(deftest ^:synchronized restarted-pools-get-a-fresh-swapped-cache-test
  (testing "the start after a stop makes a new, empty swapped-pool cache"
    (let [old-cache (#'sql-jdbc.conn/swapped-connection-pools)]
      (system/stop! @#'sql-jdbc.conn/pools-component)
      (let [new-cache ^Cache (#'sql-jdbc.conn/swapped-connection-pools)]
        (is (= {:same-cache? false, :size 0}
               {:same-cache? (identical? old-cache new-cache)
                :size        (.size new-cache)}))))))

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
