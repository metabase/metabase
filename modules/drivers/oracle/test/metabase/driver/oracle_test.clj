(ns ^:mb/driver-tests metabase.driver.oracle-test
  "Tests for specific behavior of the Oracle driver."
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.oracle-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.oracle-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [environ.core :as env]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.api.common :as api]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.oracle :as oracle]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as lib.tu.notebook]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.order-by-test :as qp-test.order-by-test]
   [metabase.query-processor.preprocess :as qp.preprocess]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.core :as sync]
   [metabase.sync.util :as sync-util]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.test.data.env :as te] ; codespell:ignore
   [metabase.test.data.interface :as tx]
   [metabase.test.data.oracle :as oracle.tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.data.sql.ddl :as ddl]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.log :as log]
   [metabase.util.log.capture :as log.capture]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.models.field :as field]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2]
   [toucan2.tools.with-temp :as t2.with-temp])
  (:import
   (java.io ByteArrayOutputStream FileInputStream)
   (java.security KeyStore)
   (java.time LocalDateTime)
   (java.util Base64)))

(set! *warn-on-reflection* true)

(use-fixtures :each (fn [thunk]
                      ;; 1. If sync fails when loading a test dataset, don't swallow the error; throw an Exception so we
                      ;;    can debug it. This is much less confusing when trying to fix broken tests.
                      ;;
                      ;; 2. Make sure we're in Honey SQL 2 mode for all the little SQL snippets we're compiling in these
                      ;;    tests.
                      (binding [sync-util/*log-exceptions-and-continue?* false]
                        (thunk))))

(deftest ^:parallel connection-details->spec-test
  (doseq [[^String message expected-spec details]
          [["You should be able to connect with an SID"
            {:classname   "oracle.jdbc.OracleDriver"
             :subprotocol "oracle:thin"
             :subname     "@localhost:1521:ORCL"}
            {:host "localhost"
             :port 1521
             :sid  "ORCL"}]
           ["You should be able to specify a Service Name with no SID"
            {:classname   "oracle.jdbc.OracleDriver"
             :subprotocol "oracle:thin"
             :subname     "@localhost:1521/MyCoolService"}
            {:host         "localhost"
             :port         1521
             :service-name "MyCoolService"}]
           ["You should be able to specify a Service Name *and* an SID"
            {:classname   "oracle.jdbc.OracleDriver"
             :subprotocol "oracle:thin"
             :subname     "@localhost:1521:ORCL/MyCoolService"}
            {:host         "localhost"
             :port         1521
             :service-name "MyCoolService"
             :sid          "ORCL"}]
           ["You should be to specify SSL with a trust store"
            {:classname                         "oracle.jdbc.OracleDriver"
             :subprotocol                       "oracle:thin"
             :subname                           (str "@(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=localhost)(PORT=1521)"
                                                     ")(CONNECT_DATA=(SID=ORCL)(SERVICE_NAME=MyCoolService)))")}
            {:host                    "localhost"
             :port                    1521
             :service-name            "MyCoolService"
             :sid                     "ORCL"
             :ssl                     true}]]]
    (let [actual-spec (sql-jdbc.conn/connection-details->spec :oracle details)
          prog-prop   (deref #'oracle/prog-name-property)]
      (is (= (dissoc expected-spec prog-prop)
             (dissoc actual-spec prog-prop))
          message)
      ;; check our truncated Oracle version of the version/UUID string
      ;; in some test cases, the version info isn't set, to the string "null" is the value
      (is (re-matches #"MB (?:null|v(?:.*)) [\-a-f0-9]*" (get actual-spec prog-prop))))))

(deftest ^:parallel require-sid-or-service-name-test
  (testing "no SID and no Service Name should throw an exception"
    (is (thrown?
         AssertionError
         (sql-jdbc.conn/connection-details->spec :oracle {:host "localhost"
                                                          :port 1521})))
    (is (= "You must specify the SID and/or the Service Name."
           (try (sql-jdbc.conn/connection-details->spec :oracle {:host "localhost"
                                                                 :port 1521})
                (catch Throwable e
                  (driver/humanize-connection-error-message :oracle (u/all-ex-messages e))))))))

;;; The Oracle thin driver reads its connect descriptor -- everything after the `@` -- as instructions, not
;;; just as an address: `@config-https://host/path` makes it fetch that URL and obey the configuration it returns,
;;; `@config-file:///path` makes it read that file, and `@ldap://host/...` makes it ask that host for the real
;;; descriptor. The details below are all built by concatenation into that descriptor, so each one has to be what it
;;; claims to be before it gets there.
(deftest ^:parallel reject-connect-descriptor-injection-test
  (doseq [[message details] [["a host naming Oracle's HTTPS configuration provider (SSRF)"
                              {:host "config-https://evil.example.com/c", :sid "ORCL"}]
                             ["a host naming Oracle's file configuration provider (local file read)"
                              {:host "config-file:///etc/passwd", :sid "ORCL"}]
                             ["a host naming an LDAP directory (SSRF + connection redirection)"
                              {:host "ldap://evil.example.com/cn=x,cn=OracleContext", :sid "ORCL"}]
                             ["a host carrying any other scheme"
                              {:host "tcps://evil.example.com", :sid "ORCL"}]
                             ["a host carrying descriptor syntax"
                              {:host "h)(PORT=1521))(ADDRESS=(HOST=evil", :sid "ORCL", :ssl true}]
                             ["a host list with a URL in it"
                              {:host "h1,config-https://evil.example.com/c", :sid "ORCL"}]
                             ["a host list with descriptor syntax in it"
                              {:host "h1,h2)(PORT=1521))(ADDRESS=(HOST=evil", :sid "ORCL", :ssl true}]
                             ["a host list with an empty entry"
                              {:host "h1,,h2", :sid "ORCL"}]
                             ["a SID that closes the CONNECT_DATA clause and adds an address"
                              {:host "h", :sid "x))(ADDRESS=(PROTOCOL=tcp)(HOST=evil)(PORT=80)", :ssl true}]
                             ["a service name that closes the CONNECT_DATA clause and adds an address"
                              {:host "h", :service-name "x))(ADDRESS=(PROTOCOL=tcp)(HOST=evil)(PORT=80)", :ssl true}]
                             ["a service name carrying connection parameters"
                              {:host "h", :service-name "svc?oracle.net.tns_admin=/etc"}]]]
    (testing message
      (testing "is refused when the details are validated"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"(?i)invalid"
             (driver/validate-db-details! :oracle details))))
      (testing "is refused when a connection spec is built, so no connection path can skip the check"
        (is (thrown-with-msg?
             clojure.lang.ExceptionInfo
             #"(?i)invalid"
             (sql-jdbc.conn/connection-details->spec :oracle details)))))))

;;; `::details` types the port as an integer, but that schema is instrumented only in dev and test, so in production a
;;; string port arrives as-is. These two go through `driver/validate-db-details!`, which is not schema-gated, so they
;;; exercise what production sees rather than what the schema would have caught first.
(deftest ^:parallel reject-port-carrying-connection-parameters-test
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"(?i)invalid"
       (driver/validate-db-details! :oracle {:host "h", :port "1521 ?oracle.net.tns_admin=/etc", :sid "ORCL"}))))

(deftest ^:parallel accept-port-sent-as-a-string-test
  (is (nil? (driver/validate-db-details! :oracle {:host "h", :port "1521", :sid "ORCL"}))))

(deftest ^:parallel accept-ordinary-connection-details-test
  (doseq [[message details] [["a hostname"      {:host "oracle.example.com", :sid "ORCL"}]
                             ["an IPv4 literal" {:host "10.0.0.4", :sid "ORCL"}]
                             ["an IPv6 literal" {:host "[2001:db8::1]", :sid "ORCL"}]
                             ["an underscore in the hostname" {:host "my_db.internal", :sid "ORCL"}]
                             ["a comma-separated list of hosts"
                              {:host "db1.example.com, 10.0.0.4,[2001:db8::1]", :service-name "svc"}]
                             ["a missing host"  {:sid "ORCL"}]
                             ["a blank host"    {:host "", :sid "ORCL"}]
                             ["a qualified service name"
                              {:host "h", :service-name "g1234_mydb_high.adb.oraclecloud.com"}]
                             ["a SID with the punctuation Oracle allows in an identifier"
                              {:host "h", :sid "MY_DB$1#x"}]]]
    (testing message
      (is (nil? (driver/validate-db-details! :oracle details)))
      (is (map? (sql-jdbc.conn/connection-details->spec :oracle details))))))

(deftest ^:parallel descriptor-details-are-normalized-test
  (testing "the value that was checked is the value the descriptor gets built from"
    (testing "surrounding whitespace is trimmed rather than passed through"
      (is (= "@localhost:1521:ORCL/MyService"
             (:subname (sql-jdbc.conn/connection-details->spec
                        :oracle
                        {:host " localhost ", :port 1521, :sid " ORCL ", :service-name " MyService "})))))
    (testing "a port sent as a string reaches the SSL descriptor as a number"
      ;; `::details` types the port as an integer, but that schema is instrumented only in dev and test, so in
      ;; production an API caller's string arrives as-is -- and `ssl-spec` formats the port with `%d`. Enforcement is
      ;; disabled here to exercise what production does.
      (is (= "@(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=h)(PORT=1521))(CONNECT_DATA=(SID=ORCL)))"
             (mu/disable-enforcement
               (:subname (sql-jdbc.conn/connection-details->spec
                          :oracle
                          {:host "h", :port "1521", :sid "ORCL", :ssl true}))))))
    (testing "a list of hosts"
      (testing "keeps the hosts in order, without the spaces around the commas"
        (is (= "@db1,db2:1521/svc"
               (:subname (sql-jdbc.conn/connection-details->spec
                          :oracle
                          {:host "db1 , db2", :port 1521, :service-name "svc"})))))
      (testing "gives one SSL address for each host, in order"
        (is (= (str "@(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=db1)(PORT=2484))"
                    "(ADDRESS=(PROTOCOL=tcps)(HOST=db2)(PORT=2484))(CONNECT_DATA=(SERVICE_NAME=svc)))")
               (:subname (sql-jdbc.conn/connection-details->spec
                          :oracle
                          {:host "db1,db2", :port 2484, :service-name "svc", :ssl true}))))))
    (testing "a blank detail names nowhere, so the defaults apply rather than an empty string reaching the descriptor"
      (is (= "@(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=localhost)(PORT=1521))(CONNECT_DATA=(SID=ORCL)))"
             (mu/disable-enforcement
               (:subname (sql-jdbc.conn/connection-details->spec
                          :oracle
                          {:host "  ", :port "", :sid "ORCL", :ssl true}))))))))

(deftest ^:parallel additional-options-warning-test
  (let [details {:host "h", :port 1521, :sid "ORCL", :additional-options "oracle.net.tns_admin=/etc"}]
    (testing "validating details warns that additional-options is ignored, so an admin saving one hears about it"
      (log.capture/with-log-messages-for-level [messages [metabase.driver.oracle :warn]]
        (driver/validate-db-details! :oracle details)
        (is (=? [{:level :warn, :message #"(?i).*additional-options.*"}]
                (messages)))))
    (testing "building a connection spec does not, since that runs for every pool and every host check"
      (log.capture/with-log-messages-for-level [messages [metabase.driver.oracle :warn]]
        (sql-jdbc.conn/connection-details->spec :oracle details)
        (is (= [] (messages)))))))

(deftest ^:parallel connection-property-allowlist-test
  (testing "only allowlisted details become JDBC connection properties"
    (testing "an extra detail key is not handed to the driver as a property"
      ;; `oracle.net.tns_admin` makes the driver read files under that directory; `oracle.net.httpsProxyHost` routes
      ;; its egress through a host of the attacker's choosing.
      (let [spec (sql-jdbc.conn/connection-details->spec
                  :oracle
                  {:host "h", :port 1521, :sid "ORCL", :user "u", :password "p"
                   (keyword "oracle.net.tns_admin")      "/etc"
                   (keyword "oracle.net.httpsProxyHost") "evil.example.com"
                   (keyword "oracle.net.ssl_server_dn_match") "false"})]
        (is (= #{:classname :subprotocol :subname :user :password (deref #'oracle/prog-name-property)}
               (set (keys spec))))))
    (testing "nor when the extra key arrives as a string rather than a keyword"
      ;; `ms/KeywordizedMap` normalizes details keys on API decode, but the allowlist is what this relies on: it keeps
      ;; named keys only, so a string key is dropped whichever way the decoding goes.
      (let [spec (sql-jdbc.conn/connection-details->spec
                  :oracle
                  {:host "h", :port 1521, :sid "ORCL"
                   "oracle.net.tns_admin" "/etc"
                   "user"                 "not-the-user"})]
        (is (= #{:classname :subprotocol :subname (deref #'oracle/prog-name-property)}
               (set (keys spec))))))
    (testing "Metabase's own bookkeeping details are not handed to the driver either"
      (let [spec (sql-jdbc.conn/connection-details->spec
                  :oracle
                  {:host "h", :port 1521, :sid "ORCL"
                   :tunnel-enabled true, :tunnel-host "bastion.example.com", :tunnel-user "tunnel"
                   :advanced-options true, :auto-run-queries true, :let-user-control-scheduling false})]
        (is (= #{:classname :subprotocol :subname (deref #'oracle/prog-name-property)}
               (set (keys spec))))))
    (testing "the SSL truststore properties the driver does need still get through"
      (let [spec (sql-jdbc.conn/connection-details->spec
                  :oracle
                  {:host "h", :port 1521, :sid "ORCL", :ssl true
                   :ssl-use-truststore            true
                   :ssl-truststore-options        "uploaded"
                   :ssl-truststore-value          "data:application/octet-stream;base64,eA=="
                   :ssl-truststore-password-value "pw"})]
        (is (= #{:classname :subprotocol :subname (deref #'oracle/prog-name-property)
                 :javax.net.ssl.trustStore :javax.net.ssl.trustStoreType :javax.net.ssl.trustStorePassword}
               (set (keys spec))))))))

(deftest ^:parallel ignore-additional-options-test
  (testing "`additional-options` is not appended to the connect descriptor"
    ;; Oracle's connection form offers no `additional-options` field, and the only place the driver honored one was
    ;; the SSL branch, where it became a `?name=value` parameter on the descriptor -- a way around the property
    ;; allowlist above.
    (is (= "@(DESCRIPTION=(ADDRESS=(PROTOCOL=tcps)(HOST=h)(PORT=1521))(CONNECT_DATA=(SID=ORCL)))"
           (:subname (sql-jdbc.conn/connection-details->spec
                      :oracle
                      {:host "h", :port 1521, :sid "ORCL", :ssl true
                       :additional-options "oracle.net.tns_admin=/etc"}))))))

(deftest ^:parallel configuration-providers-disabled-test
  (testing "Oracle's centralized configuration providers are turned off for the JVM"
    ;; They are enabled by default, and turn `@config-https://…` / `@config-file://…` descriptors into an outbound
    ;; fetch or a local file read. `(NONE)` is the driver's spelling for "no providers at all".
    (is (= "(NONE)" (System/getProperty "oracle.jdbc.configurationProviders")))))

(deftest ^:parallel connection-properties-test
  (testing "Connection properties should be returned properly (including transformation of secret types)"
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
      (let [expected [{:type :group
                       :fields [{:name "host"}
                                {:name "port"}]}
                      {:name "sid"}
                      {:name "service-name"}
                      {:name "user"}
                      {:name "password"}
                      {:name "ssl"}
                      {:name "ssl-use-keystore"}
                      {:name       "ssl-keystore-options"
                       :type       "select"
                       :options    [{:name  "Local file path"
                                     :value "local"}
                                    {:name  "Uploaded file path"
                                     :value "uploaded"}]
                       :visible-if {"ssl-use-keystore" true}}
                      {:name       "ssl-keystore-value"
                       :type       "textFile"
                       :visible-if {"ssl-keystore-options" "uploaded"}}
                      {:name       "ssl-keystore-path"
                       :type       "string"
                       :visible-if {"ssl-keystore-options" "local"}}
                      {:name "ssl-keystore-password-value"
                       :type "password"}
                      {:name "ssl-use-truststore"}
                      {:name       "ssl-truststore-options"
                       :type       "select"
                       :options    [{:name  "Local file path"
                                     :value "local"}
                                    {:name  "Uploaded file path"
                                     :value "uploaded"}]
                       :visible-if {"ssl-use-truststore" true}}
                      {:name       "ssl-truststore-value"
                       :type       "textFile"
                       :visible-if {"ssl-truststore-options" "uploaded"}}
                      {:name       "ssl-truststore-path"
                       :type       "string"
                       :visible-if {"ssl-truststore-options" "local"}}
                      {:name "ssl-truststore-password-value"
                       :type "password"}
                      {:name "tunnel-enabled"}
                      {:name "tunnel-host"}
                      {:name "tunnel-port"}
                      {:name "tunnel-user"}
                      {:name "tunnel-auth-option"}
                      {:name "tunnel-pass"}
                      {:name "tunnel-private-key"}
                      {:name "tunnel-private-key-passphrase"}
                      {:name       "tunnel-known-hosts-options"
                       :type       "select"
                       :options    [{:name  "Local file path"
                                     :value "local"}
                                    {:name  "Uploaded file path"
                                     :value "uploaded"}]
                       :visible-if {"tunnel-enabled" true}}
                      {:name       "tunnel-known-hosts-value"
                       :type       "textFile"
                       :visible-if {"tunnel-known-hosts-options" "uploaded"
                                    "tunnel-enabled" true}}
                      {:name       "tunnel-known-hosts-path"
                       :type       "string"
                       :visible-if {"tunnel-known-hosts-options" "local"
                                    "tunnel-enabled" true}}
                      {:name "advanced-options"}
                      {:name "destination-database"}
                      {:name "write-data-connection"}
                      {:name "admin-connection"}
                      {:name "auto_run_queries"}
                      {:name "let-user-control-scheduling"}
                      {:name "schedules.metadata_sync"}
                      {:name "schedules.cache_field_values"}
                      {:name "refingerprint"}]
            actual   (->> (driver/connection-properties :oracle)
                          (driver.u/connection-props-server->client :oracle))]
        (is (= (count expected) (count actual))
            (str "actual names: " (pr-str (mapv :name actual))))
        (is (=? expected actual))))))

(deftest ^:parallel test-ssh-connection
  (testing "Gets an error when it can't connect to oracle via ssh tunnel"
    (mt/test-driver :oracle
      (is (thrown?
           java.net.ConnectException
           (try
             (let [engine :oracle
                   details {:ssl            false
                            :password       "changeme"
                            :tunnel-host    "localhost"
                            :tunnel-pass    "BOGUS-BOGUS"
                            :port           5432
                            :dbname         "test"
                            :host           "localhost"
                            :tunnel-enabled true
                            ;; we want to use a bogus port here on purpose -
                            ;; so that locally, it gets a ConnectionRefused,
                            ;; and in CI it does too. Apache's SSHD library
                            ;; doesn't wrap every exception in an SshdException
                            :tunnel-port    21212
                            :tunnel-user    "bogus"}]
               (driver.u/can-connect-with-details? engine details :throw-exceptions))
             (catch Throwable e
               (loop [^Throwable e e]
                 (or (when (instance? java.net.ConnectException e)
                       (throw e))
                     (some-> (.getCause e) recur))))))))))

(deftest host-list-failover-test
  (mt/test-driver :oracle
    (testing "a host list connects through the next host when the first host does not resolve"
      (let [details (update (:details (mt/db)) :host #(str "db-down.invalid," %))]
        (is (driver/can-connect? :oracle details))
        (mt/with-temp-vals-in-db :model/Database (mt/id) {:details details}
          (is (= [[1M]]
                 (mt/rows (qp/process-query (lib/native-query (mt/metadata-provider) "SELECT 1 FROM dual"))))))))))

(deftest ^:parallel timezone-id-test
  (mt/test-driver :oracle
    (is (= (t/zone-id "Z")
           (-> (driver/db-default-timezone :oracle (lib.metadata/database (mt/metadata-provider)))
               t/zone-id
               .normalized)))))

;;; see also [[metabase.test.data.oracle/insert-all-test]]
(deftest ^:parallel insert-rows-ddl-test
  (mt/test-driver :oracle
    (testing "Make sure we're generating correct DDL for Oracle to insert all rows at once."
      (is (= [[(str "INSERT ALL"
                    " INTO \"my_db\".\"my_table\" (\"col1\", \"col2\") VALUES (?, 1)"
                    " INTO \"my_db\".\"my_table\" (\"col1\", \"col2\") VALUES (?, 2) "
                    "SELECT * FROM dual")
               "A"
               "B"]]
             (ddl/insert-rows-dml-statements :oracle (h2x/identifier :table "my_db" "my_table") [{:col1 "A", :col2 1}
                                                                                                 {:col1 "B", :col2 2}]))))))

(defn- do-with-temp-user [username f]
  (let [username (or username (mt/random-name))]
    (try
      (oracle.tx/create-user! username)
      (f username)
      (finally
        (oracle.tx/drop-user! username)))))

(defmacro ^:private with-temp-user
  "Run `body` with a temporary user bound, binding their name to `username-binding`. Use this to create the equivalent
  of temporary one-off databases. A particular username can be passed in as the binding or else one is generated with
  `mt/random-name`."
  [[username-binding & [username]] & body]
  `(do-with-temp-user ~username (fn [~username-binding] ~@body)))

(deftest ^:parallel subselect-test
  (testing "Don't try to generate queries with SELECT (...) AS source, Oracle hates `AS`"
    ;; TODO -- seems WACK that we actually have to create objects for this to work and can't just stick them in the QP
    ;; store.
    (let [mp    (lib.tu/mock-metadata-provider
                 {:database {:id     1
                             :name   "db"
                             :engine :oracle}
                  :tables   [{:id     1
                              :db-id  1
                              :schema "public"
                              :name   "table"}]
                  :fields   [{:id            1
                              :table-id      1
                              :name          "field"
                              :display-name  "Field"
                              :database-type "char"
                              :base-type     :type/Text}]})
          query (as-> (lib/query mp (lib.metadata/table mp 1)) query
                  (lib/expression query "s" (lib/expression-clause :substring [(lib.metadata/field mp 1) 2] nil))
                  (lib/with-fields query [(lib.metadata/field mp 1)
                                          (lib/expression-ref query "s")])
                  (lib/append-stage query)
                  (lib/with-fields query [(lib.tu.notebook/find-col-with-spec
                                           query (lib/fieldable-columns query) {} {:display-name "s"})])
                  (lib/limit query 3))]
      (qp.store/with-metadata-provider mp
        (let [hsql (sql.qp/mbql->honeysql :oracle query)]
          (testing (format "Honey SQL =\n%s" (u/pprint-to-str hsql))
            (is (= [["WITH \"__mb_stage_0\" AS ("
                     "  SELECT"
                     "    \"public\".\"table\".\"field\" \"field\","
                     "    SUBSTR(\"public\".\"table\".\"field\", 2) \"s\""
                     "  FROM"
                     "    \"public\".\"table\""
                     ")"
                     "SELECT"
                     "  *"
                     "FROM"
                     "  ("
                     "    SELECT"
                     "      \"__mb_source\".\"s\" \"s\""
                     "    FROM"
                     "      \"__mb_stage_0\" \"__mb_source\""
                     "  )"
                     "WHERE"
                     "  rownum <= 3"]]
                   (-> (sql.qp/format-honeysql :oracle hsql)
                       vec
                       (update 0 (partial driver/prettify-native-form :oracle))
                       (update 0 str/split-lines))))))))))

(deftest return-clobs-as-text-test
  (mt/test-driver :oracle
    (testing "Make sure Oracle CLOBs are returned as text (#9026)"
      (let [details  (:details (mt/db))
            spec     (sql-jdbc.conn/connection-details->spec :oracle details)
            execute! (fn [format-string & args]
                       (jdbc/execute! spec (apply format format-string args)))
            pk-type  (sql.tx/pk-sql-type :oracle)]
        (mt/with-model-cleanup [:model/Database :model/Secret]
          (let [[db] (database/create-databases! [{:engine   :oracle
                                                   :name     "clobs-test-db"
                                                   :details  (tx/dbdef->connection-details
                                                              :oracle
                                                              :server
                                                              (tx/get-dataset-definition defs/test-data))
                                                   :settings {:database-source-dataset-name "test-data"}}])]
            (mt/with-db db
              (with-temp-user [username]
                (execute! "CREATE TABLE \"%s\".\"messages\" (\"id\" %s, \"message\" CLOB)"            username pk-type)
                (execute! "INSERT INTO \"%s\".\"messages\" (\"id\", \"message\") VALUES (1, 'Hello')" username)
                (execute! "INSERT INTO \"%s\".\"messages\" (\"id\", \"message\") VALUES (2, NULL)"    username)
                (binding [oracle.tx/*override-describe-database-to-filter-by-db-name?* false]
                  (sync/sync-database! (mt/id) {:scan :schema}))
                (let [table    (t2/select-one :model/Table :schema username, :name "messages", :db_id (mt/id))
                      id-field (t2/select-one :model/Field :table_id (u/the-id table), :name "id")]
                  (testing "The CLOB is synced as a text field"
                    (let [base-type (t2/select-one-fn :base_type :model/Field :table_id (u/the-id table), :name "message")]
                      ;; type/OracleCLOB is important for skipping fingerprinting and field values scanning #44109
                      (is (= :type/OracleCLOB base-type))
                      (is (isa? base-type :type/Text))))
                  (is (= [[1M "Hello"]
                          [2M nil]]
                         (mt/rows
                          (qp/process-query
                           {:database (mt/id)
                            :type     :query
                            :query    {:source-table (u/the-id table)
                                       :order-by     [[:asc [:field (u/the-id id-field) nil]]]}})))))))))))))

(deftest handle-slashes-test
  (mt/test-driver :oracle
    (let [details  (:details (mt/db))
          spec     (sql-jdbc.conn/connection-details->spec :oracle details)
          execute! (fn [format-string & args]
                     (jdbc/execute! spec (apply format format-string args)))
          pk-type  (sql.tx/pk-sql-type :oracle)
          schema   (str (mt/random-name) "/")]
      (with-temp-user [username schema]
        (execute! "CREATE TABLE \"%s\".\"mess/ages/\" (\"id\" %s, \"column1\" varchar(200))" username pk-type)
        (testing "Sync can handle slashes in the schema and tablenames"
          (is (= #{"id" "column1"}
                 (into #{}
                       (map :name)
                       (:fields
                        (sql-jdbc.sync/describe-table :oracle spec {:name "mess/ages/" :schema username}))))))))))

;; let's make sure we're actually attempting to generate the correctl HoneySQL for joins and source queries so we
;; don't sit around scratching our heads wondering why the queries themselves aren't working
(deftest ^:parallel honeysql-test
  (mt/test-driver :oracle
    (testing "Correct HoneySQL form should be generated"
      (mt/with-metadata-provider (mt/id)
        (is (=? (letfn [(id
                          ([field-name database-type]
                           (id oracle.tx/session-schema "test_data_venues" field-name database-type))
                          ([table-name field-name database-type]
                           (id nil table-name field-name database-type))
                          ([schema-name table-name field-name database-type]
                           (-> (h2x/identifier :field schema-name table-name field-name)
                               (h2x/with-database-type-info database-type))))]
                  {:select [:*]
                   :from   [{:select
                             [[(id "id" "number")
                               [(h2x/identifier :field-alias "id")]]
                              [(id "name" "varchar2")
                               [(h2x/identifier :field-alias "name")]]
                              [(id "category_id" "number")
                               [(h2x/identifier :field-alias "category_id")]]
                              [(id "latitude" "binary_double")
                               [(h2x/identifier :field-alias "latitude")]]
                              [(id "longitude" "binary_double")
                               [(h2x/identifier :field-alias "longitude")]]
                              [(id "price" "number")
                               [(h2x/identifier :field-alias "price")]]]
                             :from     [[(h2x/identifier :table oracle.tx/session-schema "test_data_venues")]]
                             :join-by  [:left-join [[{:from [[(h2x/identifier :table oracle.tx/session-schema "test_data_categories")]]}
                                                     [(h2x/identifier :table-alias "test_data_categories__via__cat")]]
                                                    [:=
                                                     (id "category_id" "number")
                                                     (id "test_data_categories__via__cat" "id" "number")]]]
                             :where    [:=
                                        (id "test_data_categories__via__cat" "name" "varchar2")
                                        "BBQ"]
                             :order-by [[(id "id" "number") :asc]]}]
                   :where  [:<= [:raw "rownum"] [:inline 100]]})
                (#'sql.qp/mbql->honeysql
                 :oracle
                 (qp.preprocess/preprocess
                  (mt/mbql-query venues
                    {:source-table $$venues
                     :order-by     [[:asc $id]]
                     :filter       [:=
                                    &test_data_categories__via__cat.categories.name
                                    [:value "BBQ" {:base_type :type/Text, :semantic_type :type/Name, :database_type "VARCHAR"}]]
                     :fields       [$id $name $category_id $latitude $longitude $price]
                     :limit        100
                     :joins        [{:source-table $$categories
                                     :alias        "test_data_categories__via__cat"
                                     :strategy     :left-join
                                     :condition    [:=
                                                    $category_id
                                                    &test_data_categories__via__cat.categories.id]
                                     :fk-field-id  (mt/id :venues :category_id)
                                     :fields       :none}]})))))))))

(deftest oracle-connect-with-ssl-test
  ;; ridiculously hacky test; hopefully it can be simplified; see inline comments for full explanations
  (mt/test-driver :oracle
    (if (some-> (env/env :mb-oracle-ssl-test-ssl) Boolean/parseBoolean)
      ;; swap out :oracle env vars with any :oracle-ssl ones that were defined
      (mt/with-env-keys-renamed-by #(str/replace-first % "mb-oracle-ssl-test" "mb-oracle-test")
        ;; need to get a fresh instance of details to pick up env key changes
        (let [ssl-details  (#'oracle.tx/connection-details)
              orig-user-id api/*current-user-id*
              source-db-id (mt/id)]
          (testing "Oracle can-connect? with SSL connection"
            (is (driver/can-connect? :oracle ssl-details)))
          (testing "Sync works with SSL connection"
            (binding [sync-util/*log-exceptions-and-continue?* false
                      api/*current-user-id* (mt/user->id :crowberto)]
              (doseq [[details variant] [[ssl-details "SSL with Truststore Path"]
                                         ;; in the file upload scenario, the truststore bytes are base64 encoded
                                         ;; to the -value suffix property, and the -path suffix property is removed
                                         [(-> (assoc
                                               ssl-details
                                               :ssl-truststore-value
                                               (-> ssl-details
                                                   :ssl-truststore-path
                                                   mt/file-path->bytes
                                                   mt/bytes->base64-data-uri)
                                               :ssl-truststore-options
                                               "uploaded")
                                              (dissoc :ssl-truststore-path))
                                          "SSL with Truststore Upload"]]]
                (testing (str " " variant)
                  (mt/with-model-cleanup [:model/Database :model/Secret]
                    (let [[database] (database/create-databases! [{:engine   :oracle
                                                                   :name     (format (str variant " version of %d") source-db-id)
                                                                   :details  details
                                                                   :settings {:database-source-dataset-name "test-data"}}])]
                      (mt/with-db database
                        (testing " can sync correctly"
                          (sync/sync-database! (:id database) {:scan :schema})
                          ;; should be four tables from test-data
                          (is (= 8 (t2/count :model/Table :db_id (u/the-id database) :name [:like "test_data%"])))
                          (binding [api/*current-user-id* orig-user-id ; restore original user-id to avoid perm errors
                                    ;; we also need to rebind this dynamic var so that we can pretend "test-data" is
                                    ;; actually the name of the database, and not some variation on the :name specified
                                    ;; above, so that the table names resolve correctly in the generated query we can't
                                    ;; simply call this new temp database "test-data", because then it will no longer be
                                    ;; unique compared to the "real" "test-data" DB associated with the non-SSL (default)
                                    ;; database, and the logic within metabase.test.data.interface/metabase-instance would
                                    ;; be wrong (since we would end up with two :oracle Databases both named "test-data",
                                    ;; violating its assumptions, in case the app DB ends up in an inconsistent state)
                                    tx/*database-name-override* "test-data"
                                    ;; Only run the embedded test with the :oracle driver. For example, run it with :h2
                                    ;; results in errors because of column name formatting.
                                    te/*test-drivers* (constantly #{:oracle})] ; codespell:ignore te
                            (testing " and execute a query correctly"
                              (qp-test.order-by-test/order-by-test)))))))))))))
      (log/warn (u/format-color 'yellow
                                "Skipping %s because %s env var is not set"
                                "oracle-connect-with-ssl-test"
                                "MB_ORACLE_SSL_TEST_SSL")))))

(deftest ^:parallel text-equals-empty-string-test
  (mt/test-driver :oracle
    (testing ":= with empty string should work correctly (#13158)"
      (mt/dataset airports
        (is (= [1M]
               (mt/first-row
                (mt/run-mbql-query airport {:aggregation [:count], :filter [:= $code ""]}))))))))

(deftest ^:parallel custom-expression-between-test
  (mt/test-driver :oracle
    (testing "Custom :between expression should work (#15538)"
      (let [query (mt/mbql-query nil
                    {:source-query {:native (str "select 42 as \"val\","
                                                 " cast(to_timestamp('09-APR-2021') AS date) as \"date\","
                                                 " to_timestamp('09-APR-2021') AS \"timestamp\" "
                                                 "from dual")}
                     :aggregation  [[:aggregation-options
                                     [:sum-where
                                      [:field "val" {:base-type :type/Decimal}]
                                      [:between [:field "date" {:base-type :type/Date}] "2021-01-01" "2021-12-31"]]
                                     {:name "CE", :display-name "CE"}]]})]
        (mt/with-native-query-testing-context query
          (is (= [42M]
                 (mt/first-row (qp/process-query query)))))))))

(deftest ^:parallel escape-alias-test
  (testing "Oracle should strip double quotes and null characters from identifiers"
    (is (= "ABC_D_E__FG_H"
           (driver/escape-alias :oracle "ABC\"D\"E\"\u0000FG\u0000H")))))

(deftest read-timestamp-with-tz-test
  (mt/test-driver :oracle
    (testing "We should return TIMESTAMP WITH TIME ZONE columns correctly"
      (let [test-date "2024-12-20 16:05:00 US/Eastern"
            sql       (format "SELECT TIMESTAMP '%s' AS timestamp_tz FROM dual" test-date)
            query     (-> (mt/native-query {:query sql})
                          (assoc-in [:middleware :format-rows?] false))]
        (doseq [report-tz ["UTC" "US/Pacific"]]
          (mt/with-temporary-setting-values [report-timezone report-tz]
            (mt/with-native-query-testing-context query
              (testing "The value should come back from driver with original zone info, regardless of report timezone"
                (is (= (t/offset-date-time (u.date/parse test-date) "US/Eastern")
                       (ffirst (mt/rows (qp/process-query query)))))))))))))

(deftest read-timestamp-with-local-tz-test
  (mt/test-driver :oracle
    (testing "We should return TIMESTAMP WITH LOCAL TIME ZONE columns correctly"
      (let [test-date  "2024-12-20 16:05:00 US/Pacific"
            sql        (format "SELECT CAST(TIMESTAMP '%s' AS TIMESTAMP WITH LOCAL TIME ZONE) AS timestamp_tz FROM dual" test-date)
            query      (-> (mt/native-query {:query sql})
                           (assoc-in [:middleware :format-rows?] false))
            spec       #(sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
            old-format (-> (jdbc/query (spec) "SELECT value FROM NLS_SESSION_PARAMETERS WHERE PARAMETER = 'NLS_TIMESTAMP_TZ_FORMAT'")
                           ffirst
                           val)
            do-with-temp-tz-format (fn [thunk]
                                     ;; verify that the value is independent of NLS_TIMESTAMP_TZ_FORMAT
                                     (jdbc/execute! (spec) "ALTER SESSION SET NLS_TIMESTAMP_TZ_FORMAT = 'YYYY-MM-DD HH:MI'")
                                     (thunk)
                                     (jdbc/execute! (spec) (format "ALTER SESSION SET NLS_TIMESTAMP_TZ_FORMAT = '%s'" old-format)))]
        (do-with-temp-tz-format
         (fn []
           (doseq [report-tz ["UTC" "US/Pacific"]]
             (mt/with-temporary-setting-values [report-timezone report-tz]
               (mt/with-native-query-testing-context query
                 (is (= (t/zoned-date-time (u.date/parse test-date) report-tz)
                        (ffirst (mt/rows (qp/process-query query))))))))))))))

(mt/defdataset date-cols-with-datetime-values
  [["dates_with_time" [{:field-name "date_with_time"
                        :base-type {:native "DATE"}}]
    [[(t/offset-date-time 2024 11 5 12 12 12)]
     [(t/offset-date-time 2024 11 6 13 13 13)]]]])

(deftest ^:parallel date-column-filtering-test
  (mt/test-driver :oracle
    (mt/dataset date-cols-with-datetime-values
      (testing "Oracle's DATE columns are mapped to type/DateTime (#49440)"
        (testing "Synced field is correctly mapped"
          (let [date-field (t2/select-one :model/Field
                                          :table_id (t2/select-one-fn :id :model/Table :db_id (mt/id))
                                          :name "date_with_time")]
            (is (=? {:base_type     :type/DateTime
                     :database_type "DATE"}
                    date-field))))))))

(deftest ^:parallel date-column-filtering-test-2
  (mt/test-driver :oracle
    (mt/dataset date-cols-with-datetime-values
      (testing "Oracle's DATE columns are mapped to type/DateTime (#49440)"
        (testing "Filtering with day temporal unit returns expected results"
          (let [query (mt/mbql-query dates_with_time
                        {:filter [:= [:field %date_with_time {:temporal-unit :day}] "2024-11-06"]})]
            (mt/with-native-query-testing-context query
              (is (= [[2M "2024-11-06T13:13:13Z"]]
                     (mt/rows (qp/process-query query)))))))))))

(deftest ^:parallel date-column-filtering-test-3
  (mt/test-driver :oracle
    (mt/dataset date-cols-with-datetime-values
      (testing "Oracle's DATE columns are mapped to type/DateTime (#49440)"
        (testing "Filtering by datetime returns expected results"
          (let [query (mt/mbql-query dates_with_time
                        {:filter [:= [:field %date_with_time {:base-type :type/DateTime}] "2024-11-05T12:12:12"]})]
            (mt/with-native-query-testing-context query
              (is (= [[1M "2024-11-05T12:12:12Z"]]
                     (mt/rows (qp/process-query query)))))))))))

(deftest ^:parallel repro-49433-test
  (mt/test-driver
    :oracle
    (let [mp (mt/metadata-provider)
          query (as-> (lib/query mp (lib.metadata/table mp (mt/id :orders))) $
                  (lib/aggregate $ (lib/count))
                  (lib/breakout $ (m/find-first (comp #{"Category"} :display-name)
                                                (lib/breakoutable-columns $)))
                  (lib/breakout $ (lib/with-temporal-bucket
                                    (m/find-first (comp #{"Created At"} :display-name)
                                                  (lib/breakoutable-columns $))
                                    :minute))
                  (lib/limit $ 1))]
      (testing "Column has effective_type DateTime (#49433)"
        (is (=? {:effective_type :type/DateTime}
                (m/find-first (comp #{"created_at"} :name)
                              (mt/cols (qp/process-query query)))))))))

(deftest ^:parallel date-filter-variable
  (testing "Date filter variables work against date-times"
    (mt/test-driver
      :oracle
      (mt/dataset
        date-cols-with-datetime-values
        (doseq [widget-type [:date/single :date/all-options]]
          (let [query (mt/native-query
                       {:query "SELECT *
                               FROM \"mb_test\".\"date_cols_with_datetime_values_dates_with_time\"
                               WHERE {{date_filter}}"
                        :template-tags {"date_filter"
                                        {:name         "date_filter"
                                         :display-name "Date Filter"
                                         :type         :dimension
                                         :dimension    [:field (mt/id :date_cols_with_datetime_values_dates_with_time :date_with_time) nil]
                                         :widget-type  widget-type}}})
                query-with-params (assoc query :parameters [{:type   widget-type
                                                             :target [:dimension [:template-tag "date_filter"]]
                                                             :value  "2024-11-06"}])]
            (is (= [[2M "2024-11-06T13:13:13Z"]]
                   (mt/rows
                    (qp/process-query query-with-params))))))))))

(deftest ^:parallel inline-local-date-time-test
  (mt/test-driver
    :oracle
    (let [mp (mt/metadata-provider)
          query (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                    (lib/aggregate (lib/count)))
          date-field (m/find-first (comp #{"Date"} :display-name) (lib/filterable-columns query))]
      (doseq [[x y] (partition-all 2 ["1970-01-01 00:00:00"
                                      "to_date('1970-01-01 00:00:00', 'YYYY-MM-DD HH24:MI:SS')"
                                      "1970-01-01 10:09:08"
                                      "to_date('1970-01-01 10:09:08', 'YYYY-MM-DD HH24:MI:SS')"
                                      "1970-01-01 10:09:08.000"
                                      "to_date('1970-01-01 10:09:08', 'YYYY-MM-DD HH24:MI:SS')"
                                      "1970-01-01 10:09:08.001"
                                      "timestamp '1970-01-01 10:09:08.001'"
                                      ;; Oracle can't resolve less than milliseconds, so cast to date since we don't lose anything
                                      "1970-01-01 10:09:08.0001"
                                      "to_date('1970-01-01 10:09:08', 'YYYY-MM-DD HH24:MI:SS')"])]
        (testing (format "`%s` should use `%s`" x y)
          (is (= y (sql.qp/inline-value :oracle (u.date/parse x))))
          (let [query (-> query (lib/filter (lib/> date-field x)))
                results (qp/process-query query)]
            (is (str/includes? (get-in results [:data :native_form]) y))
            (is (= [[1000]] (mt/formatted-rows [int] results)))))))))

(deftest ^:parallel native-relative-dates-against-date-test
  (testing "Relate date times against native queries use appropriate parameter types"
    (mt/test-driver
      :oracle
      (mt/dataset
        date-cols-with-datetime-values
        (let [query (mt/native-query
                     {:query "SELECT * FROM \"mb_test\".\"date_cols_with_datetime_values_dates_with_time\" WHERE {{date_filter}}"
                      :template-tags
                      {"date_filter"
                       {:name         "date_filter"
                        :display-name "Date Filter"
                        :type         :dimension
                        :widget-type :date/relative
                        :dimension    [:field (mt/id
                                               :date_cols_with_datetime_values_dates_with_time :date_with_time) nil]}}})]
          (doseq [value ["past30days" "past3hours"]
                  :let [query-with-params (assoc query :parameters [{:type   :date/relative
                                                                     :value  value
                                                                     :target [:dimension [:template-tag "date_filter"]]}])
                        parameters (:params (qp.compile/compile query-with-params))]]
            (is (= 2 (count parameters)))
            (is (= [LocalDateTime LocalDateTime] (map type parameters)))))))))

(deftest ^:parallel nest-window-functions-test
  (mt/test-driver
    :oracle
    (let [mp (mt/metadata-provider)
          orders            (lib.metadata/table mp (mt/id :orders))
          orders-created-at (lib.metadata/field mp (mt/id :orders :created_at))
          orders-id         (lib.metadata/field mp (mt/id :orders :id))
          products-category (m/find-first (fn [col]
                                            (= (:id col) (mt/id :products :category)))
                                          (lib/visible-columns (lib/query mp orders)))
          _                 (assert (some? products-category))
          query             (-> (lib/query mp orders)
                                (lib/filter (lib/> orders-id 5000))
                                (lib/aggregate (lib/count))
                                (lib/aggregate (lib/cum-count))
                                (lib/breakout (lib/with-temporal-bucket orders-created-at :year))
                                (lib/breakout products-category))]
      (is (= 20 (count (mt/rows (qp/process-query query))))))))

(deftest ^:parallel table-privileges-test
  (mt/test-driver :oracle
    (testing "`current-user-table-privileges` returns correct structure and privileges"
      (let [conn-spec   (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))
            privileges  (sql-jdbc.sync/current-user-table-privileges :oracle conn-spec)]
        (is (seq privileges) "Should return at least one table")
        (doseq [priv privileges]
          (is (= #{:role :schema :table :select :update :insert :delete}
                 (set (keys priv)))
              "Should have all required keys")
          (is (nil? (:role priv)))
          (is (string? (:schema priv)))
          (is (string? (:table priv)))
          (is (boolean? (:select priv)))
          (is (boolean? (:update priv)))
          (is (boolean? (:insert priv)))
          (is (boolean? (:delete priv))))
        (testing "Test tables should appear with at least SELECT privilege"
          (let [test-tables (filter (fn [priv] (str/includes? (u/upper-case-en (:table priv)) "ORDERS")) privileges)]
            (is (seq test-tables) "ORDERS table should be found in privileges")
            (is (every? :select test-tables))))
        (testing "Owned tables should have full DML privileges"
          (let [test-tables (filter (fn [priv] (str/includes? (u/upper-case-en (:table priv)) "ORDERS")) privileges)]
            (is (every? (fn [priv] (and (:insert priv) (:update priv) (:delete priv))) test-tables)
                "Owner should have insert, update, and delete on owned tables")))))))
(defn- do-with-nls-territory
  "Execute `thunk` with all Oracle connections using the given `nls-territory` (e.g. \"ARGENTINA\").
  Wraps `do-with-connection-with-options` to run ALTER SESSION on each connection."
  [nls-territory thunk]
  (let [orig-method (get-method sql-jdbc.execute/do-with-connection-with-options :oracle)]
    (try
      (defmethod sql-jdbc.execute/do-with-connection-with-options :oracle
        [driver db-or-id-or-spec options f]
        (orig-method driver db-or-id-or-spec options
                     (fn [^java.sql.Connection conn]
                       (.execute (.createStatement conn)
                                 (str "ALTER SESSION SET NLS_TERRITORY = '" nls-territory "'"))
                       (f conn))))
      (thunk)
      (finally
        (defmethod sql-jdbc.execute/do-with-connection-with-options :oracle
          [driver db-or-id-or-spec options f]
          (orig-method driver db-or-id-or-spec options f))))))

(deftest day-of-week-nls-territory-test
  (testing "day-of-week extraction should respect NLS_TERRITORY setting (#57794)"
    (mt/test-driver :oracle
      (mt/dataset date-cols-with-datetime-values
        (do-with-nls-territory
         "ARGENTINA"
         (fn []
           ;; 2024-11-05 is a Tuesday.
           ;; With start-of-week = sunday, Tuesday should be day-of-week 3.
           ;; The bug: Oracle's TO_CHAR(date, 'D') returns day numbers relative to NLS_TERRITORY.
           ;; With ARGENTINA (Monday=1), TO_CHAR returns 2 for Tuesday, but the driver assumes
           ;; Sunday=1 (AMERICA convention), so it incorrectly reports Tuesday as day 2 instead of 3.
           (mt/with-temporary-setting-values [start-of-week :sunday]
             (let [mp    (mt/metadata-provider)
                   base  (lib/query mp (lib.metadata/table mp (mt/id :dates_with_time)))
                   date  (lib.tu.notebook/find-col-with-spec base (lib/filterable-columns base)
                                                             {:is-main-group true} "Date With Time")
                   query (-> base
                             (lib/aggregate (lib/count))
                             (lib.tu.notebook/add-breakout
                              {:is-main-group true} "Date With Time"
                              {:col-fn #(lib/with-temporal-bucket % :day-of-week)})
                             (lib/filter (lib/= (lib/with-temporal-bucket date :day) "2024-11-05")))]
               (mt/with-native-query-testing-context query
                 (is (= [[3 1]]
                        (mt/formatted-rows [int int] (qp/process-query query)))))))))))))

(deftest ^:parallel two-contains-filters-formatted-correct-test
  (testing "a query with two contains filters should be formatted correctly (#74086)"
    (mt/test-driver :oracle
      (let [mp         (mt/metadata-provider)
            id-field   (lib.metadata/field mp (mt/id :people :id))
            name-field (lib.metadata/field mp (mt/id :people :name))
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :people)))
                      (lib/filter (lib/and
                                   (lib/contains name-field "Alice")
                                   (lib/contains name-field "ice")))
                      (lib/with-fields [id-field name-field]))
            result (qp/process-query query)
            native-sql (-> result :data :native_form :query)
            prettified-sql (driver/prettify-native-form driver/*driver* native-sql)
            native-query (lib/native-query mp prettified-sql)]
        (is (= "SELECT\n  *\nFROM\n  (\n    SELECT\n      \"mb_test\".\"test_data_people\".\"id\" \"id\",\n      \"mb_test\".\"test_data_people\".\"name\" \"name\"\n    FROM\n      \"mb_test\".\"test_data_people\"\n    WHERE\n      (\n        \"mb_test\".\"test_data_people\".\"name\" LIKE '%Alice%' ESCAPE CHR(92)\n      )\n      AND (\n        \"mb_test\".\"test_data_people\".\"name\" LIKE '%ice%' ESCAPE CHR(92)\n      )\n  )\nWHERE\n  rownum <= 1048575"
               prettified-sql))
        (is (= [[1345 "Alice Connelly"]]
               (mt/formatted-rows [int str] result)
               (mt/formatted-rows [int str] (qp/process-query native-query))))))))

(deftest table-row-count-estimates-test
  (mt/test-driver :oracle
    (let [database (lib.metadata/database (mt/metadata-provider))
          venues   (t2/select-one :model/Table :id (mt/id :venues))
          describe #(into [] (:tables (driver/describe-database :oracle database)))
          find     (fn [tables] (m/find-first (comp #{(:name venues)} :name) tables))]
      (testing "describe-database gives venues its row count estimate, from the statistics in ALL_TABLES"
        (jdbc/execute! (sql-jdbc.conn/db->pooled-connection-spec database)
                       ;; quoted, since DBMS_STATS makes an unquoted name upper case
                       ["BEGIN DBMS_STATS.GATHER_TABLE_STATS(?, ?); END;"
                        (str \" (:schema venues) \") (str \" (:name venues) \")])
        (is (= 100 (:estimated_row_count (find (describe))))))
      (testing "when the estimates cannot be read, the tables come without them"
        (mt/with-dynamic-fn-redefs [oracle/query-row-count-estimates (fn [_driver _conn] (throw (ex-info "no estimates" {})))]
          (let [tables (describe)]
            (is (seq tables))
            (is (not-any? #(contains? % :estimated_row_count) tables))))))))

(deftest row-count-estimates-left-out-tables-test
  (mt/test-driver :oracle
    (let [database  (lib.metadata/database (mt/metadata-provider))
          spec      (sql-jdbc.conn/db->pooled-connection-spec database)
          owner     (:schema (t2/select-one :model/Table :id (mt/id :venues)))
          temporary "ROW_COUNT_ESTIMATES_TEMPORARY"
          estimates #(sql-jdbc.execute/do-with-connection-with-options
                      :oracle database nil
                      (fn [conn] (#'oracle/query-row-count-estimates :oracle conn)))]
      (testing "The tables of the excluded system schemas are left out"
        (testing "premise: SYS has tables with statistics"
          (is (seq (jdbc/query spec ["SELECT table_name FROM all_tables WHERE owner = 'SYS' AND num_rows > 0"]))))
        (is (not-any? (set (sql-jdbc.sync/excluded-schemas :oracle)) (map first (keys (estimates))))))
      (testing "Temporary tables are left out"
        (jdbc/execute! spec [(format "CREATE GLOBAL TEMPORARY TABLE \"%s\".\"%s\" (x NUMBER) ON COMMIT PRESERVE ROWS"
                                     owner temporary)])
        (try
          ;; shared statistics, which ALL_TABLES shows to every session; quoted, since DBMS_STATS makes an unquoted
          ;; name upper case
          (jdbc/execute! spec ["BEGIN DBMS_STATS.SET_TABLE_PREFS(?, ?, 'GLOBAL_TEMP_TABLE_STATS', 'SHARED'); END;"
                               (str \" owner \") (str \" temporary \")])
          (jdbc/execute! spec ["BEGIN DBMS_STATS.SET_TABLE_STATS(?, ?, numrows => 10); END;"
                               (str \" owner \") (str \" temporary \")])
          (testing "premise: the temporary table has statistics"
            (is (seq (jdbc/query spec ["SELECT 1 FROM all_tables WHERE owner = ? AND table_name = ? AND num_rows = 10"
                                       owner temporary]))))
          (is (not (contains? (estimates) [owner temporary])))
          (finally
            (jdbc/execute! spec [(format "DROP TABLE \"%s\".\"%s\"" owner temporary)])))))))

(deftest row-count-estimates-query-time-limit-test
  (let [options (atom nil)]
    (mt/with-dynamic-fn-redefs [jdbc/query (fn [_db _sql-params & [opts]] (reset! options opts) [])]
      (#'oracle/query-row-count-estimates :oracle nil))
    (testing "The query is sent with a 15 second limit"
      (is (= 15 (:timeout @options))))))

(deftest ^:parallel table-row-count-estimates-feature-test
  (testing "Oracle declares row count estimates"
    (is (true? (driver/database-supports? :oracle :metadata/table-row-count-estimates nil)))))

(deftest ^:parallel discrete-percentile-test
  (sql.qp-test-util/test-percentile-sql {:engine :oracle}
                                        (assoc sql.qp-test-util/standard-percentile-sql
                                               :continuous-median "MEDIAN(\"PUBLIC\".\"VENUES\".\"PRICE\")")))

(defn- keystore-data-uri [^String type ^String password]
  (let [store (doto (KeyStore/getInstance type)
                (.load nil nil))
        out   (ByteArrayOutputStream.)]
    (.store store out (.toCharArray password))
    (str "data:application/octet-stream;base64," (.encodeToString (Base64/getEncoder) (.toByteArray out)))))

(defn- open-keystore [^String type path ^String password]
  (with-open [in (FileInputStream. (str path))]
    (doto (KeyStore/getInstance type)
      (.load in (.toCharArray password)))))

(deftest ^:parallel uploaded-jks-keystore-and-truststore-open-test
  (testing "uploaded JKS keystores and truststores are decoded and open with the detected type (#28129)"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :oracle
                {:host "h", :port 1521, :sid "ORCL", :ssl true
                 :ssl-use-keystore              true
                 :ssl-keystore-options          "uploaded"
                 :ssl-keystore-value            (keystore-data-uri "JKS" "pw")
                 :ssl-keystore-password-value   "pw"
                 :ssl-use-truststore            true
                 :ssl-truststore-options        "uploaded"
                 :ssl-truststore-value          (keystore-data-uri "JKS" "pw")
                 :ssl-truststore-password-value "pw"})]
      (is (instance? KeyStore (open-keystore (:javax.net.ssl.keyStoreType spec) (:javax.net.ssl.keyStore spec) "pw")))
      (is (instance? KeyStore (open-keystore (:javax.net.ssl.trustStoreType spec) (:javax.net.ssl.trustStore spec) "pw"))))))

(defn- do-with-statistics-table!
  "Create a table with a unique name that starts with `prefix` in the test schema, with the columns of `columns-sql`,
  fill it with `insert-sql` (with `%s` for the quoted table name), gather its statistics unless `gather?` is false, and
  call `f` with a map of the Lib `:database`, the JDBC `:spec`, the quoted table name `:qname`, the `:table` and its
  `:fields`, one for each of `fields`: a column name, or a map of the Field's attributes. Drop the table after."
  [{:keys [prefix columns-sql insert-sql fields gather?] :or {gather? true}} f]
  (let [database   (lib.metadata/database (mt/metadata-provider))
        spec       (sql-jdbc.conn/db->pooled-connection-spec database)
        schema     oracle.tx/session-schema
        table-name (str prefix "_" (u/lower-case-en (mt/random-name)))
        qname      (format "\"%s\".\"%s\"" schema table-name)]
    (jdbc/execute! spec [(str "CREATE TABLE " qname " " columns-sql)])
    (try
      (when insert-sql
        (jdbc/execute! spec [(format insert-sql qname)]))
      (when gather?
        (jdbc/execute! spec [(format "BEGIN DBMS_STATS.GATHER_TABLE_STATS('\"%s\"', '\"%s\"'); END;"
                                     schema table-name)]))
      (mt/with-temp [:model/Table table {:db_id (mt/id) :name table-name :schema schema}]
        (let [fields (mapv (fn [field]
                             (t2/insert-returning-instance!
                              :model/Field
                              (merge (t2.with-temp/with-temp-defaults :model/Field)
                                     {:table_id (:id table)}
                                     (if (string? field) {:name field} field))))
                           fields)]
          (f {:database database :spec spec :qname qname :table table :fields fields})))
      (finally
        (jdbc/execute! spec [(str "DROP TABLE " qname " PURGE")])))))

(defn- dbms-stats!
  "Run the `DBMS_STATS` procedure call `call` on `table`, with `%s` for its quoted schema and `%s` for its quoted name."
  [spec table call]
  (jdbc/execute! spec [(str "BEGIN DBMS_STATS."
                            (format call (str "'\"" (:schema table) "\"'") (str "'\"" (:name table) "\"'"))
                            "; END;")]))

(defn- table-statistics
  "The answer of [[driver/table-statistics]] for `table` and `fields`, with `want` when it is given."
  ([database table fields]
   (table-statistics database table fields nil))
  ([database table fields want]
   (driver/table-statistics :oracle database table fields (cond-> {:max-cost :metadata} want (assoc :want want)))))

(def ^:private nine-values-and-unique
  "A table of 1,000 rows: `nine_values` has 9 values and NULL in a tenth of the rows, and `unique_values` is unique."
  {:prefix      "kb_stats"
   :columns-sql "(\"nine_values\" NUMBER, \"unique_values\" NUMBER)"
   :insert-sql  (str "INSERT INTO %s SELECT CASE WHEN MOD(LEVEL, 10) = 0 THEN NULL ELSE MOD(LEVEL, 10) END, LEVEL"
                     " FROM dual CONNECT BY LEVEL <= 1000")
   :fields      ["nine_values" "unique_values"]})

(def ^:private catalog-estimate
  "The origin of the parts of an answer from the statistics of a gather of all the rows."
  {:source :catalog :kind :estimate})

(deftest ^:parallel real-time-statistics-test
  (testing "real-time statistics, and the column NOTES of ALL_TAB_STATISTICS, came with Oracle 19c"
    (is (false? (#'oracle/real-time-statistics? {:dbms-version {:semantic-version [18 4 0 0 0]}})))
    (is (true? (#'oracle/real-time-statistics? {:dbms-version {:semantic-version [19 3]}})))
    (is (true? (#'oracle/real-time-statistics? {})))))

(deftest table-statistics-test
  (mt/test-driver :oracle
    (is (driver.u/supports? :oracle :table-statistics (mt/db)))
    (testing "the optimizer statistics: distinct counts and nil fractions"
      (do-with-statistics-table!
       nine-values-and-unique
       (fn [{:keys [database table] [nine unique :as fields] :fields}]
         (let [answer (table-statistics database table fields)]
           (is (mr/validate ::driver/table-statistics.result answer))
           (testing "a distinct count that counts NULL as a value, as a sample does"
             (is (= 10 (get-in answer [:fields (:id nine) :fingerprint :global :distinct-count]))))
           (is (= 0.1 (get-in answer [:fields (:id nine) :fingerprint :global :nil%])))
           (is (= 1000 (get-in answer [:fields (:id unique) :fingerprint :global :distinct-count])))
           (is (= catalog-estimate (get-in answer [:fields (:id nine) :origin])))
           (is (= {:value 1000 :origin catalog-estimate} (:row-count answer)))))))))

(deftest table-statistics-want-test
  (mt/test-driver :oracle
    (do-with-statistics-table!
     nine-values-and-unique
     (fn [{:keys [database table fields]}]
       (testing "only the row count when that is what is wanted"
         (is (= {:row-count {:value 1000 :origin catalog-estimate}}
                (table-statistics database table fields #{:row-count}))))
       (testing "only the fingerprints when that is what is wanted, as sync asks"
         (let [answer (table-statistics database table fields #{:fingerprint})]
           (is (not (contains? answer :row-count)))
           (is (= (set (map :id fields)) (set (keys (:fields answer)))))))
       (testing "nothing that is not wanted"
         (is (= {} (table-statistics database table fields #{:values}))))))))

(deftest table-statistics-later-column-gather-test
  (mt/test-driver :oracle
    (testing "a later gather of some columns: only those, since the others' statistics are older than the row count"
      (do-with-statistics-table!
       nine-values-and-unique
       (fn [{:keys [database spec table] [nine unique] :fields}]
         ;; `LAST_ANALYZED` has a resolution of one second
         (Thread/sleep 1100)
         (dbms-stats! spec table "GATHER_TABLE_STATS(%s, %s, method_opt => 'FOR COLUMNS \"nine_values\"')")
         (is (= #{(:id nine)}
                (set (keys (:fields (table-statistics database table [nine unique])))))))))))

(deftest table-statistics-no-statistics-test
  (mt/test-driver :oracle
    (testing "a table with no statistics: nothing"
      (do-with-statistics-table!
       (assoc nine-values-and-unique :gather? false)
       (fn [{:keys [database table fields]}]
         (is (= {} (table-statistics database table fields))))))))

(deftest table-statistics-stale-test
  (mt/test-driver :oracle
    (testing "stale statistics: nothing"
      (do-with-statistics-table!
       nine-values-and-unique
       (fn [{:keys [database spec qname table fields]}]
         (jdbc/execute! spec [(str "INSERT INTO " qname " SELECT 1, LEVEL + 1000 FROM dual CONNECT BY LEVEL <= 500")])
         (jdbc/execute! spec ["BEGIN DBMS_STATS.FLUSH_DATABASE_MONITORING_INFO; END;"])
         (is (= {} (table-statistics database table fields))))))))

(deftest table-statistics-partitioned-table-test
  (mt/test-driver :oracle
    (do-with-statistics-table!
     {:prefix      "kb_stats_part"
      :columns-sql (str "(\"k\" NUMBER, \"n\" NUMBER, \"z\" NUMBER) PARTITION BY RANGE (\"k\")"
                        " (PARTITION p1 VALUES LESS THAN (500), PARTITION p2 VALUES LESS THAN (MAXVALUE))")
      :insert-sql  (str "INSERT INTO %s SELECT LEVEL, CASE WHEN LEVEL <= 100 THEN NULL ELSE 1 END, NULL"
                        " FROM dual CONNECT BY LEVEL <= 1000")
      :fields      ["k" "n" "z"]}
     (fn [{:keys [database spec table] [k n z :as fields] :fields}]
       (let [answer (table-statistics database table fields)]
         (testing "has the row count and nil fractions of the whole table, not of a partition"
           (is (= {:value 1000 :origin catalog-estimate} (:row-count answer)))
           (is (= {:global {:distinct-count 1000 :nil% 0.0}} (get-in answer [:fields (:id k) :fingerprint])))
           (is (= {:global {:distinct-count 2 :nil% 0.1}} (get-in answer [:fields (:id n) :fingerprint]))))
         (testing "a column of NULLs only: a nil fraction of 1 and no distinct count"
           (is (= {:global {:nil% 1.0}} (get-in answer [:fields (:id z) :fingerprint])))))
       (testing "statistics with more NULLs than rows: nothing for the column"
         (dbms-stats! spec table "SET_COLUMN_STATS(%s, %s, '\"n\"', nullcnt => 5000)")
         (let [answer (table-statistics database table fields)]
           (is (nil? (get-in answer [:fields (:id n)])))
           (is (some? (get-in answer [:fields (:id k)])))))))))

(deftest table-statistics-empty-table-test
  (mt/test-driver :oracle
    (testing "an empty table: a row count of 0 and no fingerprint"
      (do-with-statistics-table!
       {:prefix "kb_stats_empty" :columns-sql "(\"a\" NUMBER)" :fields ["a"]}
       (fn [{:keys [database table fields]}]
         (is (= {:row-count {:value 0 :origin catalog-estimate}}
                (table-statistics database table fields))))))))

(deftest table-statistics-column-above-long-range-test
  (mt/test-driver :oracle
    (testing "a column statistic above the range of a long: nothing for that column, and the others are answered"
      (do-with-statistics-table!
       {:prefix      "kb_stats_huge_cols"
        :columns-sql "(\"a\" NUMBER, \"b\" NUMBER, \"c\" NUMBER)"
        :insert-sql  (str "INSERT INTO %s SELECT MOD(LEVEL, 3), MOD(LEVEL, 3), MOD(LEVEL, 5)"
                          " FROM dual CONNECT BY LEVEL <= 100")
        :fields      ["a" "b" "c"]}
       (fn [{:keys [database spec table] [a b c :as fields] :fields}]
         (dbms-stats! spec table "SET_COLUMN_STATS(%s, %s, '\"a\"', distcnt => 1e20, nullcnt => 0)")
         (dbms-stats! spec table "SET_COLUMN_STATS(%s, %s, '\"b\"', distcnt => 3, nullcnt => 1e20)")
         (let [answer (table-statistics database table fields #{:fingerprint})]
           (is (mr/validate ::driver/table-statistics.result answer))
           (is (nil? (get-in answer [:fields (:id a)])))
           (is (nil? (get-in answer [:fields (:id b)])))
           (is (= {:global {:distinct-count 5 :nil% 0.0}} (get-in answer [:fields (:id c) :fingerprint])))))))))

(deftest table-statistics-row-count-above-long-range-test
  (mt/test-driver :oracle
    (testing "a row count above the range of a long: no row count and no fingerprints"
      (do-with-statistics-table!
       {:prefix      "kb_stats_huge_rows"
        :columns-sql "(\"a\" NUMBER)"
        :insert-sql  "INSERT INTO %s SELECT MOD(LEVEL, 3) FROM dual CONNECT BY LEVEL <= 100"
        :fields      ["a"]}
       (fn [{:keys [database spec table fields]}]
         (dbms-stats! spec table "SET_TABLE_STATS(%s, %s, numrows => 1e20)")
         ;; a later column set keeps the column as recent as the table, so the row passes the query
         (dbms-stats! spec table "SET_COLUMN_STATS(%s, %s, '\"a\"', distcnt => 3, nullcnt => 0)")
         (is (= {} (table-statistics database table fields))))))))

(deftest table-statistics-distinct-count-at-most-row-count-test
  (mt/test-driver :oracle
    (do-with-statistics-table!
     {:prefix      "kb_stats_dc_gt_rows"
      :columns-sql "(\"a\" NUMBER, \"b\" NUMBER)"
      :insert-sql  (str "INSERT INTO %s SELECT CASE WHEN LEVEL <= 2 THEN NULL ELSE MOD(LEVEL, 3) END, LEVEL"
                        " FROM dual CONNECT BY LEVEL <= 10")
      :fields      ["a" "b"]}
     (fn [{:keys [database spec table] [a b :as fields] :fields}]
       (dbms-stats! spec table "SET_COLUMN_STATS(%s, %s, '\"a\"', distcnt => 1000000, nullcnt => 2)")
       (let [answer (table-statistics database table fields #{:fingerprint})]
         (testing "a distinct count above the rows that are not NULL: nothing for the column"
           (is (nil? (get-in answer [:fields (:id a)]))))
         (testing "a column with ordinary statistics keeps its distinct count"
           (is (= 10 (get-in answer [:fields (:id b) :fingerprint :global :distinct-count])))))))))

(deftest table-statistics-sampled-gather-test
  (mt/test-driver :oracle
    (do-with-statistics-table!
     {:prefix      "kb_stats_sampled"
      :columns-sql "(\"a\" NUMBER, \"b\" NUMBER)"
      :insert-sql  "INSERT INTO %s SELECT MOD(LEVEL, 100), LEVEL FROM dual CONNECT BY LEVEL <= 20000"
      :fields      ["a" "b"]}
     (fn [{:keys [database spec table] [a b :as fields] :fields}]
       (testing "a gather of all the rows is an estimate"
         (is (= catalog-estimate (get-in (table-statistics database table fields) [:fields (:id a) :origin]))))
       (dbms-stats! spec table "GATHER_TABLE_STATS(%s, %s, estimate_percent => 1)")
       (testing "premise: the gather read a sample of the rows"
         (let [{:keys [num_rows sample_size]} (first (jdbc/query spec [(str "SELECT num_rows, sample_size"
                                                                            " FROM all_tab_statistics"
                                                                            " WHERE owner = ? AND table_name = ?"
                                                                            " AND partition_name IS NULL")
                                                                       (:schema table) (:name table)]))]
           (is (< sample_size num_rows))))
       (testing "a gather of a sample of the rows is sampled"
         (let [answer (table-statistics database table fields)]
           (is (= :sampled (get-in answer [:fields (:id a) :origin :kind])))
           (is (= :sampled (get-in answer [:fields (:id b) :origin :kind])))
           (is (= :sampled (get-in answer [:row-count :origin :kind])))))))))

(defn- gather-table-then-column-a!
  "Gather `table`, add 3,000 rows with `b` NULL, and gather only its column `a`, in one call. Returns whether the
  column `b` and the table have the same `LAST_ANALYZED`."
  [spec qname table]
  (jdbc/execute! spec [(str "DELETE FROM " qname " WHERE \"a\" = 100")])
  (jdbc/execute! spec [(format (str "BEGIN"
                                    " DBMS_STATS.GATHER_TABLE_STATS('\"%1$s\"', '\"%2$s\"');"
                                    " INSERT INTO %3$s SELECT 100, NULL FROM dual CONNECT BY LEVEL <= 3000;"
                                    " COMMIT;"
                                    " DBMS_STATS.GATHER_TABLE_STATS('\"%1$s\"', '\"%2$s\"',"
                                    " method_opt => 'FOR COLUMNS \"a\"');"
                                    " END;")
                               (:schema table) (:name table) qname)])
  (= 1 (count (jdbc/query spec [(str "SELECT 1 FROM all_tab_col_statistics c"
                                     " JOIN all_tab_statistics t ON t.owner = c.owner AND t.table_name = c.table_name"
                                     " AND t.partition_name IS NULL"
                                     " WHERE c.owner = ? AND c.table_name = ? AND c.column_name = 'b'"
                                     " AND c.last_analyzed = t.last_analyzed")
                                (:schema table) (:name table)]))))

(deftest table-statistics-column-gather-same-second-test
  (mt/test-driver :oracle
    (do-with-statistics-table!
     {:prefix      "kb_stats_same_second"
      :columns-sql "(\"a\" NUMBER, \"b\" NUMBER)"
      :insert-sql  (str "INSERT INTO %s SELECT MOD(LEVEL, 10), CASE WHEN MOD(LEVEL, 10) = 0 THEN NULL ELSE LEVEL END"
                        " FROM dual CONNECT BY LEVEL <= 1000")
      :fields      ["a" "b"]}
     (fn [{:keys [database spec qname table] [a b :as fields] :fields}]
       (testing "premise: the column `b` has the same `LAST_ANALYZED` as the table's later row count"
         (is (some (fn [_] (gather-table-then-column-a! spec qname table)) (range 5))))
       (let [answer (table-statistics database table fields)]
         (testing "the column gathered last is answered"
           (is (= {:distinct-count 11 :nil% 0.0} (get-in answer [:fields (:id a) :fingerprint :global]))))
         (testing "a column whose statistics are older than the rows is not answered"
           (is (nil? (get-in answer [:fields (:id b)])))))))))

(deftest fingerprints-use-optimizer-statistics-test
  (mt/test-driver :oracle
    (testing "sync takes the distinct count of a column from the optimizer statistics, which read all the rows"
      (do-with-statistics-table!
       {:prefix      "kb_stats_big"
        :columns-sql "(\"k\" NUMBER)"
        :insert-sql  "INSERT INTO %s SELECT LEVEL FROM dual CONNECT BY LEVEL <= 20000"
        :fields      [{:name "k" :base_type :type/Integer :database_type "NUMBER"}]}
       (fn [{:keys [table] [k] :fields}]
         (binding [sync.fingerprint/*refingerprint?* true]
           (sync.fingerprint/fingerprint-table! table))
         (let [{:keys [fingerprint fingerprint_origin]} (first (field/with-fingerprint-origins
                                                                 [(t2/select-one :model/Field :id (:id k))]))]
           (testing "premise: the sample reads at most 10,000 rows, so it counts at most 10,000 values"
             (is (= 10000 table-rows-sample/max-sample-rows)))
           (is (= 20000 (get-in fingerprint [:global :distinct-count])))
           (is (= #{"global.distinct-count" "global.nil%"} (set (map :part (:parts fingerprint_origin)))))
           (is (every? #(= [:catalog :estimate] [(:source %) (:kind %)]) (:parts fingerprint_origin)))))))))
