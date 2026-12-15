(ns ^:mb/driver-tests metabase.driver.presto-jdbc-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.presto-jdbc-test]}}}}}}
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [honey.sql :as sql]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.presto-jdbc :as presto-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.test :as qp]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.presto-jdbc :as data.presto-jdbc]
   [metabase.test.fixtures :as fixtures]
   [metabase.util.json :as json]
   [metabase.warehouses.core :as warehouses]
   [toucan2.core :as t2])
  (:import
   (com.sun.net.httpserver HttpExchange HttpHandler HttpServer)
   (java.io File)
   (java.net InetSocketAddress)
   (java.sql DriverManager SQLException SQLTimeoutException SQLTransientConnectionException)
   (java.util Properties)))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(deftest ^:parallel describe-database-test
  (mt/test-driver :presto-jdbc
    (is (= {:tables #{{:name "test_data_categories" :schema "default"}
                      {:name "test_data_checkins" :schema "default"}
                      {:name "test_data_users" :schema "default"}
                      {:name "test_data_venues" :schema "default"}}}
           (-> (driver/describe-database :presto-jdbc (lib.metadata/database (mt/metadata-provider)))
               (update :tables #(into #{} (filter (comp #{"test_data_categories"
                                                          "test_data_venues"
                                                          "test_data_checkins"
                                                          "test_data_users"}
                                                        :name)) %)))))))

(deftest ^:parallel query-canceled-test
  (testing "Presto time-limit errors count as cancellations"
    (is (true? (driver/query-canceled? :presto-jdbc (SQLException. "Time limit exceeded" nil 131075)))))
  (testing "JDBC timeout exceptions count as cancellations"
    (is (true? (driver/query-canceled? :presto-jdbc (SQLTimeoutException.)))))
  (testing "Access errors do not count as cancellations"
    (is (false? (driver/query-canceled? :presto-jdbc (SQLException. "Access denied" nil 4))))))

(deftest ^:parallel describe-table-test
  (mt/test-driver :presto-jdbc
    (is (= {:name   "test_data_venues"
            :schema "default"
            :fields #{{:name          "name",
                       ;; for HTTP based Presto driver, this is coming back as varchar(255)
                       ;; however, for whatever reason, the DESCRIBE statement results do not return the length
                       :database-type "varchar"
                       :base-type     :type/Text
                       :database-position 1}
                      {:name          "latitude"
                       :database-type "double"
                       :base-type     :type/Float
                       :database-position 3}
                      {:name          "longitude"
                       :database-type "double"
                       :base-type     :type/Float
                       :database-position 4}
                      {:name          "price"
                       :database-type "integer"
                       :base-type     :type/Integer
                       :database-position 5}
                      {:name          "category_id"
                       :database-type "integer"
                       :base-type     :type/Integer
                       :database-position 2}
                      {:name          "id"
                       :database-type "integer"
                       :base-type     :type/Integer
                       :database-position 0}}}
           (driver/describe-table :presto-jdbc (lib.metadata/database (mt/metadata-provider)) (t2/select-one 'Table :id (mt/id :venues)))))))

(deftest ^:parallel table-rows-sample-test
  (mt/test-driver :presto-jdbc
    (is (= [[1 "Red Medicine"]
            [2 "Stout Burgers & Beers"]
            [3 "The Apple Pan"]
            [4 "Wurstküche"]
            [5 "Brite Spot Family Restaurant"]]
           (->> (table-rows-sample/table-rows-sample (t2/select-one :model/Table :id (mt/id :venues))
                                                     [(t2/select-one :model/Field :id (mt/id :venues :id))
                                                      (t2/select-one :model/Field :id (mt/id :venues :name))]
                                                     (constantly conj))
                (sort-by first)
                (take 5))))))

(deftest ^:parallel page-test
  (testing ":page clause"
    (let [honeysql (sql.qp/apply-top-level-clause :presto-jdbc :page
                                                  {:select   [[:default.categories.name :name] [:default.categories.id :id]]
                                                   :from     [:default.categories]
                                                   :order-by [[:default.categories.id :asc]]}
                                                  {:page {:page  2
                                                          :items 5}})]
      (is (= [["SELECT"
               "  \"name\","
               "  \"id\""
               "FROM"
               "  ("
               "    SELECT"
               "      \"default\".\"categories\".\"name\" AS \"name\","
               "      \"default\".\"categories\".\"id\" AS \"id\","
               "      row_number() OVER ("
               "        ORDER BY"
               "          \"default\".\"categories\".\"id\" ASC"
               "      ) AS \"__rownum__\""
               "    FROM"
               "      \"default\".\"categories\""
               "    ORDER BY"
               "      \"default\".\"categories\".\"id\" ASC"
               "  )"
               "WHERE"
               "  \"__rownum__\" > 5"
               "LIMIT"
               "  5"]]
             (-> (sql.qp/format-honeysql :presto-jdbc honeysql)
                 (update 0 #(str/split-lines (driver/prettify-native-form :presto-jdbc %)))))))))

(deftest ^:parallel db-default-timezone-test
  (mt/test-driver :presto-jdbc
    (is (= "UTC"
           (driver/db-default-timezone :presto-jdbc (lib.metadata/database (mt/metadata-provider)))))))

(deftest ^:synchronized template-tag-timezone-test
  (mt/test-driver :presto-jdbc
    (testing "Make sure date params work correctly when report timezones are set (#10487)"
      (mt/with-temporary-setting-values [report-timezone "Asia/Hong_Kong"]
        (is (= [[(t/local-date "2014-08-02")
                 (t/local-date "2014-08-02")]]
               (mt/rows
                (qp/process-query
                 {:database     (mt/id)
                  :type         :native
                  :middleware   {:format-rows? false} ; turn off formatting so we can check the raw local date objs
                  :native       {:query         "SELECT {{date}}, cast({{date}} AS date)"
                                 :template-tags {:date {:name "date" :display_name "Date" :type "date"}}}
                  :parameters   [{:type   "date/single"
                                  :target ["variable" ["template-tag" "date"]]
                                  :value  "2014-08-02"}]}))))))))

(deftest ^:parallel splice-strings-test
  (mt/test-driver :presto-jdbc
    (let [query (mt/mbql-query venues
                  {:aggregation [[:count]]
                   :filter      [:= $name "wow"]})]
      (testing "The native query returned in query results should use user-friendly splicing"
        (is (= (str "SELECT COUNT(*) AS \"count\" "
                    "FROM \"default\".\"test_data_venues\" "
                    "WHERE \"default\".\"test_data_venues\".\"name\" = 'wow'")
               (:query (qp.compile/compile-with-inline-parameters query))
               (-> (qp/process-query query) :data :native_form :query)))))))

(deftest ^:parallel connection-tests
  (testing "db-name is correct in all cases"
    (doseq [[c s expected] [[nil nil ""]
                            ["" "" ""]
                            ["my_catalog" nil "my_catalog"]
                            ["my_catalog" "" "my_catalog"]
                            ["my_catalog" "my_schema" "my_catalog/my_schema"]]]
      (is (= expected (#'presto-jdbc/db-name c s)))))
  (testing "jdbc-spec is correct"
    (is (= {:classname   "com.facebook.presto.jdbc.PrestoDriver"
            :subname     "//my-presto-server:1234/my_catalog?Option1=Value1&Option2=Value2"
            :subprotocol "presto"}
           (#'presto-jdbc/jdbc-spec {:host "my-presto-server"
                                     :port 1234
                                     :catalog "my_catalog"
                                     :schema nil
                                     :additional-options "Option1=Value1&Option2=Value2"})))))

(deftest ^:parallel honeysql-tests
  (mt/test-driver :presto-jdbc
    (mt/with-metadata-provider (mt/id)
      (testing "Complex HoneySQL conversions work as expected"
        (testing "unix-timestamp with microsecond precision"
          (is (= [["DATE_ADD("
                   "  'millisecond',"
                   "  mod((1623963256123456 / 1000), 1000),"
                   "  FROM_UNIXTIME((1623963256123456 / 1000) / 1000, 'UTC')"
                   ")"]]
                 (-> (sql/format-expr (sql.qp/unix-timestamp->honeysql :presto-jdbc :microseconds [:raw 1623963256123456]))
                     (update 0 #(str/split-lines (driver/prettify-native-form :presto-jdbc %)))))))))))

(defn- clone-db-details
  "Clones the details of the current DB ensuring fresh copies for the secrets
  (keystore and truststore)."
  []
  (-> (:details (mt/db))
      (dissoc :ssl-keystore-id :ssl-keystore-password-id
              :ssl-truststore-id :ssl-truststore-password-id)
      (merge (select-keys (data.presto-jdbc/db-connection-details)
                          [:ssl-keystore-path :ssl-keystore-password-value
                           :ssl-truststore-path :ssl-truststore-password-value]))))

(defn- execute-ddl! [ddl-statements]
  (mt/with-driver :presto-jdbc
    (sql-jdbc.execute/do-with-connection-with-options
     :presto-jdbc
     (sql-jdbc.conn/connection-details->spec :presto-jdbc (clone-db-details))
     {:write? true}
     (fn [^java.sql.Connection conn]
       (doseq [ddl-stmt ddl-statements]
         (with-open [stmt (.prepareStatement conn ddl-stmt)]
           (.executeUpdate stmt)))))))

(deftest specific-schema-sync-test
  (mt/test-driver :presto-jdbc
    (testing "When a specific schema is designated, only that one is synced"
      (let [s           "specific_schema"
            t           "specific_table"
            db-details  (clone-db-details)
            with-schema (assoc db-details :schema s)]
        (execute-ddl! [(format "DROP TABLE IF EXISTS %s.%s" s t)
                       (format "DROP SCHEMA IF EXISTS %s" s)
                       (format "CREATE SCHEMA %s" s)
                       (format "CREATE TABLE %s.%s (pk INTEGER, val1 VARCHAR(512))" s t)])
        (mt/with-temp [:model/Database db {:engine :presto-jdbc, :name "Temp Presto JDBC Schema DB", :details with-schema}]
          (mt/with-db db
            ;; same as test_data, but with schema, so should NOT pick up venues, users, etc.
            (sync/sync-database! (:id db))
            (is (= [{:name t, :schema s, :db_id (mt/id)}]
                   (map #(select-keys % [:name :schema :db_id]) (t2/select :model/Table :db_id (mt/id)))))))
        (execute-ddl! [(format "DROP TABLE %s.%s" s t)
                       (format "DROP SCHEMA %s" s)])))))

(deftest describe-database-skips-unreadable-tables-test
  (mt/test-driver :presto-jdbc
    (testing "describe-database skips a view whose source table was dropped"
      (let [schema   "unreadable_schema"
            drop-all [(format "DROP VIEW IF EXISTS %s.broken_view" schema)
                      (format "DROP VIEW IF EXISTS %s.readable_view" schema)
                      (format "DROP TABLE IF EXISTS %s.dropped_table" schema)
                      (format "DROP TABLE IF EXISTS %s.readable_table" schema)
                      (format "DROP SCHEMA IF EXISTS %s" schema)]]
        (execute-ddl! drop-all)
        (try
          ;; The view still appears in SHOW TABLES, but SELECT on it fails.
          (execute-ddl! [(format "CREATE SCHEMA %s" schema)
                         (format "CREATE TABLE %s.readable_table (pk INTEGER)" schema)
                         (format "CREATE VIEW %s.readable_view AS SELECT pk FROM %s.readable_table" schema schema)
                         (format "CREATE TABLE %s.dropped_table (pk INTEGER)" schema)
                         (format "CREATE VIEW %s.broken_view AS SELECT pk FROM %s.dropped_table" schema schema)
                         (format "DROP TABLE %s.dropped_table" schema)])
          (let [details (assoc (clone-db-details) :schema schema)]
            (mt/with-temp-env-var-value! [mb-jdbc-data-warehouse-max-connection-pool-size "1"
                                          mb-jdbc-data-warehouse-connection-pool-checkout-timeout-ms "5000"]
              (mt/with-temp [:model/Database db {:engine  :presto-jdbc
                                                 :name    "Temp Presto JDBC unreadable tables DB"
                                                 :details details}]
                (let [database    (driver.u/ensure-lib-database db)
                      data-source (mt/original-fn #'sql-jdbc.execute/do-with-resolved-connection-data-source)
                      checkouts   (atom 0)]
                  (mt/with-dynamic-fn-redefs [sql-jdbc.execute/do-with-resolved-connection-data-source
                                              (fn [driver database options]
                                                (swap! checkouts inc)
                                                (data-source driver database options))]
                    (is (= #{{:name "readable_table", :schema schema}
                             {:name "readable_view", :schema schema}}
                           (:tables (driver/describe-database :presto-jdbc database)))))
                  (is (= 1 @checkouts))))))
          (finally
            (execute-ddl! drop-all)))))))

(defn- do-with-presto-http!
  [respond f]
  (let [server (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
        port   (.getPort (.getAddress server))
        base   (str "http://127.0.0.1:" port)
        shared {:id       "query"
                :infoUri  (str base "/info")
                :stats    {:state "FINISHED"}
                :warnings []}]
    (.createContext server "/"
                    (reify HttpHandler
                      (handle [_ exchange]
                        (with-open [^HttpExchange exchange exchange]
                          (let [sql (String. (.readAllBytes (.getRequestBody exchange)) "UTF-8")]
                            (when-let [response (respond base exchange sql)]
                              (if (number? response)
                                (.sendResponseHeaders exchange (int response) -1)
                                (let [body (.getBytes ^String (json/encode (merge shared response)) "UTF-8")]
                                  (.set (.getResponseHeaders exchange) "Content-Type" "application/json")
                                  (.sendResponseHeaders exchange 200 (alength body))
                                  (with-open [out (.getResponseBody exchange)]
                                    (.write out body))))))))))
    (.start server)
    (try
      (f port)
      (finally
        (.stop server 0)))))

(def ^:private varchar-type
  {:type "varchar", :typeSignature {:rawType "varchar", :arguments []}})

(defn- probe-error
  [code error-name error-type]
  {:stats {:state "FAILED"}
   :error {:message   (str error-name " from probe")
           :errorCode code
           :errorName error-name
           :errorType error-type}})

(defn- do-with-presto-probe!
  "Call `(f db tables statements)` with a database whose Presto server is a stub. The stub lists `table-names` in
  schema `default` and answers the SELECT probe on each with `(probe-response base table-name)`. `tables` maps each
  name to its active Table row, and `statements` holds every SQL statement the stub received."
  [{:keys [table-names probe-response]
    :or   {table-names    ["readable"]
           probe-response (constantly {:columns [(assoc varchar-type :name "_")], :data []})}}
   f]
  (let [statements (atom [])]
    (do-with-presto-http!
     (fn [base ^HttpExchange exchange sql]
       (when (seq sql)
         (swap! statements conj sql))
       (cond
         (= "/v1/statement/next" (.getPath (.getRequestURI exchange)))
         502

         (str/starts-with? sql "SHOW TABLES")
         {:columns [(assoc varchar-type :name "Table")]
          :data    (mapv vector table-names)}

         (str/starts-with? sql "DESCRIBE")
         {:columns (mapv #(assoc varchar-type :name %) ["Column" "Type" "Extra" "Comment"])
          :data    [["pk" "integer" "" ""]]}

         (str/includes? sql "WHERE 1 <> 1 LIMIT 0")
         (probe-response base (second (re-find #"FROM \"default\"\.\"([^\"]+)\"" sql)))

         :else
         {:columns [], :updateType "SET SESSION"}))
     (fn [port]
       (mt/with-temp [:model/Database db {:engine  :presto-jdbc
                                          :details {:host    "127.0.0.1"
                                                    :port    port
                                                    :user    "test"
                                                    :ssl     false
                                                    :catalog "test_data"
                                                    :schema  "default"}}]
         (mt/with-db db
           (let [tables (into {}
                              (map (fn [table-name]
                                     [table-name (t2/insert-returning-instance! :model/Table
                                                                                {:db_id  (:id db)
                                                                                 :schema "default"
                                                                                 :name   table-name
                                                                                 :active true})]))
                              table-names)]
             (f db tables statements))))))))

(defn- active?
  [table]
  (t2/select-one-fn :active :model/Table :id (:id table)))

(deftest sync-probes-with-plain-statements-test
  (mt/test-driver :presto-jdbc
    (testing "sync sends the listing, DESCRIBE and probe as plain statements, without PREPARE"
      (do-with-presto-probe!
       {}
       (fn [db tables statements]
         (is (not (instance? Throwable (sync/sync-db-metadata! (:id db)))))
         (is (true? (active? (get tables "readable"))))
         (is (some #(str/includes? % "WHERE 1 <> 1 LIMIT 0") @statements))
         (is (some #(str/starts-with? % "DESCRIBE") @statements))
         (is (not-any? #(re-find #"^PREPARE \S+ FROM (SHOW|DESCRIBE|SELECT TRUE AS)" %) @statements)))))))

(deftest sync-preserves-tables-on-probe-transport-error-test
  (mt/test-driver :presto-jdbc
    (doseq [[scenario probe-response expected]
            [["gateway failure while executing the probe" (constantly 502) "Error executing query"]
             ["gateway failure while fetching the probe's results"
              (fn [base _table-name]
                ;; The columns let `execute` return, so the failure comes from reading the result set.
                {:columns [(assoc varchar-type :name "_")]
                 :nextUri (str base "/v1/statement/next")
                 :stats   {:state "RUNNING"}})
              "Error fetching results"]]]
      (testing scenario
        (do-with-presto-probe!
         {:probe-response probe-response}
         (fn [db tables _statements]
           (let [error (try
                         (sync/sync-db-metadata! (:id db))
                         nil
                         (catch SQLTransientConnectionException e e))]
             (is (instance? SQLTransientConnectionException error))
             (is (some #(= expected (ex-message %))
                       (take-while some? (iterate ex-cause error))))
             (is (true? (active? (get tables "readable")))))))))))

(deftest sync-keeps-tables-on-unclear-probe-error-test
  (mt/test-driver :presto-jdbc
    (doseq [[code error-name error-type] [[65536 "GENERIC_INTERNAL_ERROR" "INTERNAL_ERROR"]
                                          [131074 "QUERY_QUEUE_FULL" "INSUFFICIENT_RESOURCES"]
                                          [16777216 "HIVE_METASTORE_ERROR" "EXTERNAL"]]]
      (testing (str error-name " keeps the table and lets sync finish")
        (do-with-presto-probe!
         {:probe-response (constantly (probe-error code error-name error-type))}
         (fn [db tables _statements]
           (is (not (instance? Throwable (sync/sync-db-metadata! (:id db)))))
           (is (true? (active? (get tables "readable"))))))))))

(deftest sync-retires-unreadable-tables-test
  (mt/test-driver :presto-jdbc
    (doseq [[code error-name] [[1 "SYNTAX_ERROR"]
                               [4 "PERMISSION_DENIED"]]]
      (testing (str error-name " retires the table")
        (do-with-presto-probe!
         {:table-names    ["readable" "unreadable"]
          :probe-response (fn [_base table-name]
                            (if (= "unreadable" table-name)
                              (probe-error code error-name "USER_ERROR")
                              {:columns [(assoc varchar-type :name "_")], :data []}))}
         (fn [db tables _statements]
           (sync/sync-db-metadata! (:id db))
           (is (true? (active? (get tables "readable"))))
           (is (false? (active? (get tables "unreadable"))))))))))

(deftest sync-keeps-tables-when-every-probe-is-denied-test
  (mt/test-driver :presto-jdbc
    (testing "when every probe is denied, sync keeps the tables, since the denial is likely about the session"
      (do-with-presto-probe!
       {:table-names    ["first" "second"]
        :probe-response (constantly (probe-error 4 "PERMISSION_DENIED" "USER_ERROR"))}
       (fn [db tables _statements]
         (sync/sync-db-metadata! (:id db))
         (is (true? (active? (get tables "first"))))
         (is (true? (active? (get tables "second")))))))))

(deftest ^:parallel test-database-connection-test
  (mt/test-driver :presto-jdbc
    (testing "can-test-database-connection works properly"
      ;; for whatever reason, :let-user-control-scheduling is the only "always available" option that goes into details
      ;; the others (ex: :auto_run_queries and :refingerprint) are one level up (fields in the model, not in the details
      ;; JSON blob)
      (let [db-details (assoc (:details (mt/db)) :let-user-control-scheduling false)]
        (is (nil? (warehouses/test-database-connection :presto-jdbc db-details)))))))

(deftest kerberos-properties-test
  (testing "Kerberos related properties are set correctly"
    (mt/with-temp-env-var-value! [mb-readable-paths "/path/to"]
      (let [details {:host                         "presto-server"
                     :port                         7778
                     :catalog                      "my-catalog"
                     :kerberos                     true
                     :ssl                          true
                     :kerberos-config-path         "/path/to/krb5.conf"
                     :kerberos-principal           "alice@DOMAIN.COM"
                     :kerberos-remote-service-name "HTTP"
                     :kerberos-keytab-path         "/path/to/client.keytab"}
            jdbc-spec (sql-jdbc.conn/connection-details->spec :presto-jdbc details)]
        (is (= (str "//presto-server:7778/my-catalog?KerberosPrincipal=alice@DOMAIN.COM"
                    "&KerberosRemoteServiceName=HTTP&KerberosKeytabPath=/path/to/client.keytab"
                    "&KerberosConfigPath=/path/to/krb5.conf")
               (:subname jdbc-spec)))))))

(deftest kerberos-file-paths-must-be-readable-test
  (testing "the Kerberos keytab, config and credential-cache paths are files on the Metabase host an admin types in, so
            they have to be somewhere `readable-paths` allows"
    (let [details {:host "presto-server" :port 7778 :catalog "my-catalog" :kerberos true :ssl true
                   :kerberos-principal "alice@DOMAIN.COM"}
          spec    #(sql-jdbc.conn/connection-details->spec :presto-jdbc (merge details %))]
      (mt/with-temp-env-var-value! [mb-readable-paths "/allowed-dir"]
        (doseq [extra [{:kerberos-keytab-path "/etc/krb5.keytab"}
                       {:kerberos-config-path "/etc/krb5.conf"}
                       {:kerberos-credential-cache-path "/tmp/../etc/krb5cc"}
                       {:kerberos-credential-cache-path "FILE:/etc/krb5cc"}]]
          (testing (pr-str extra)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed" (spec extra)))))
        (testing "paths inside an allowed directory, and credential caches that are not files, are accepted"
          (doseq [extra [{:kerberos-keytab-path "/allowed-dir/client.keytab"
                          :kerberos-config-path "/allowed-dir/krb5.conf"}
                         {:kerberos-credential-cache-path "FILE:/allowed-dir/krb5cc"}
                         {:kerberos-credential-cache-path "KEYRING:persistent:1000"}]]
            (is (map? (spec extra)) (pr-str extra))))))))

(defn- create-dummy-keystore
  "Creates and empty file for simulating a JKS."
  ^File [prefix]
  (doto (File/createTempFile prefix ".jks")
    .deleteOnExit))

(deftest ^:parallel ssl-store-properties-test
  (testing "SSL keystore and truststore properties are added as URL parameters"
    (let [keystore   (create-dummy-keystore "keystore")
          truststore (create-dummy-keystore "truststore")
          details    {:host                          "presto-server"
                      :port                          7778
                      :catalog                       "my-catalog"
                      :additional-options            "additional-options"
                      :ssl                           true
                      :ssl-use-keystore              true
                      :ssl-keystore-path             (.getPath keystore)
                      :ssl-keystore-password-value   "keystorepass"
                      :ssl-use-truststore            true
                      :ssl-truststore-path           (.getPath truststore)
                      :ssl-truststore-password-value "truststorepass"}]
      (try
        (is (= (format (str "//presto-server:7778/my-catalog?additional-options"
                            "&SSLKeyStorePath=%s"
                            "&SSLKeyStorePassword=keystorepass"
                            "&SSLTrustStorePath=%s"
                            "&SSLTrustStorePassword=truststorepass")
                       (.getCanonicalPath keystore)
                       (.getCanonicalPath truststore))
               (:subname (sql-jdbc.conn/connection-details->spec :presto-jdbc details))))
        (finally
          (.delete truststore)
          (.delete keystore))))))

(deftest ^:parallel bytes-to-varbinary-test
  (is (= ["FROM_BASE64(?)" "YSBzdHJpbmc="]
         (sql/format (sql.qp/->honeysql :presto-jdbc (.getBytes "a string"))))))

(deftest ^:parallel column->field-test
  (testing "no field comment with blank column"
    (is (= {:name "foo"
            :database-type "integer"
            :base-type :type/Integer
            :database-position 0}
           (#'presto-jdbc/column->field 0 {:column "foo" :type "integer" :comment ""}))))
  (testing "field comment included with non-blank column"
    (is (= {:name "foo"
            :database-type "integer"
            :base-type :type/Integer
            :database-position 0
            :field-comment "foo comment"}
           (#'presto-jdbc/column->field 0 {:column "foo" :type "integer" :comment "foo comment"})))))

(deftest ^:parallel row-struct-column-test
  (mt/test-driver :presto-jdbc
    (testing "STRUCT/ROW-typed columns can be queried (#19841)"
      (is (= [[{"foo" "bar"}]]
             (->> "SELECT CAST(ROW('bar') AS ROW(foo VARCHAR))"
                  (lib/native-query (mt/metadata-provider))
                  (qp/process-query)
                  (mt/rows)))))))

(defn- do-with-presto-cancellation!
  "Run `f` with a Presto HTTP endpoint that cancels after its first page of rows."
  [f]
  (do-with-presto-http!
   (fn [base ^HttpExchange exchange _sql]
     (cond
       (= "DELETE" (.getRequestMethod exchange))
       204

       (= "/next" (.getPath (.getRequestURI exchange)))
       {:stats {:state "FAILED"}
        :error {:message "Query was canceled", :sqlState nil, :errorCode 3
                :errorName "USER_CANCELED", :errorType "USER_ERROR", :retriable false}}

       :else
       {:nextUri (str base "/next")
        :columns [{:name "x", :type "bigint", :typeSignature {:rawType "bigint", :arguments []}}]
        :data    [[1]]
        :stats   {:state "RUNNING"}}))
   f))

(deftest presto-server-cancellation-is-qp-error-test
  (mt/test-driver :presto-jdbc
    (Class/forName "com.facebook.presto.jdbc.PrestoDriver")
    (do-with-presto-cancellation!
     (fn [port]
       (with-open [conn (DriverManager/getConnection (str "jdbc:presto://127.0.0.1:" port)
                                                     (doto (Properties.) (.setProperty "user" "test")))
                   stmt (.createStatement conn)
                   rs (.executeQuery stmt "SELECT 1 AS x")]
         (is (.next rs))
         (let [failure (try (.next rs) (catch SQLException e e))]
           (is (nil? (.getSQLState ^SQLException failure)))
           (is (= 3 (.getErrorCode ^SQLException failure)))
           (is (true? (driver/query-canceled? :presto-jdbc failure)))))
       (mt/with-temp [:model/Database db {:engine :presto-jdbc
                                          :details {:host "127.0.0.1", :port port, :user "test", :ssl false}}]
         (mt/with-db db
           (is (=? {:status :failed, :error_type :qp}
                   (qp/process-query (qp/userland-query (lib/native-query (mt/metadata-provider) "SELECT 1 AS x")))))))))))

(deftest ^:parallel url-building-details-reject-separators-test
  (doseq [details [{:host "localhost" :port 8080 :catalog "c" :schema "a?b"}
                   {:host "localhost" :port 8080 :catalog "c" :schema "a%26b"}]]
    (testing (pr-str details)
      (is (=? {:status-code 400}
              (try (driver.u/validate-connection-parameters! :presto-jdbc details)
                   nil
                   (catch clojure.lang.ExceptionInfo e
                     (ex-data e))))))))

(deftest ^:parallel stage-ctes-presto-version-test
  (testing "Stage CTEs only on Presto 0.272 and later: before 0.272 a `?` in a `WITH` binds in the wrong order (QUE-1294)"
    (doseq [[version expected] [["0.295"       true]
                                ["0.272"       true]
                                ["0.272-edge4" true]
                                ["1.0"         true]
                                ["0.271"       false]
                                ["0.215"       false]
                                ["unknown"     false]]]
      (testing (pr-str version)
        ;; The JDBC driver records `[0 0]` as the semantic version, whatever the server version is.
        (is (= expected
               (driver/database-supports? :presto-jdbc :stage-ctes
                                          {:dbms-version {:flavor           "Presto"
                                                          :version          version
                                                          :semantic-version [0 0]}})))))
    (testing "No recorded version"
      (is (false? (driver/database-supports? :presto-jdbc :stage-ctes {:dbms-version nil})))
      (is (false? (driver/database-supports? :presto-jdbc :stage-ctes nil))))
    (testing "The test database still uses stage CTEs"
      (mt/test-driver :presto-jdbc
        (is (true? (driver/database-supports? :presto-jdbc :stage-ctes
                                              (lib.metadata/database (mt/metadata-provider)))))))))
