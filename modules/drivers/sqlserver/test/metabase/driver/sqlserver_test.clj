(ns ^:mb/driver-tests metabase.driver.sqlserver-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query {:namespaces [metabase.driver.sqlserver-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.sqlserver-test]}}}}}}
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [colorize.core :as colorize]
   [honey.sql :as sql]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.workspaces.provisioning :as ws.provisioning]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.common.table-rows-sample :as table-rows-sample]
   [metabase.driver.common.table-rows-sample-test :as table-rows-sample-test]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as driver.sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.sqlserver :as sqlserver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.expression :as lib.expression]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.preprocess :as qp.preprocess]
   ;; binds mock metadata providers via the ambient store, which the code under test reads
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.query-processor.test-util :as qp.test-util]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.sql-tools.settings :as sql-tools.settings]
   [metabase.sync.analyze.fingerprint :as sync.fingerprint]
   [metabase.sync.core :as sync]
   [metabase.test :as mt]
   [metabase.test.data.interface :as tx]
   [metabase.test.util.timezone :as test.tz]
   [metabase.transforms-base.init]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.malli.registry :as mr]
   [metabase.warehouse-schema.models.field :as field]
   [next.jdbc]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(deftest ^:parallel default-schema-test
  (mt/test-driver :sqlserver
    (is (= "dbo"
           (driver.sql/default-schema :sqlserver (lib.metadata/database (mt/metadata-provider)))))))

(deftest ^:parallel hour-bucketing-time-without-database-type-test
  (testing (str "Hour bucketing on a TIME-typed expression without `:database-type` (as happens for "
                "fields referenced by name from a source query, #75193) should use TIMEFROMPARTS and "
                "not produce a DATETIME2FROMPARTS result that requires a date component")
    (let [expr (h2x/with-type-info :test_col {:effective-type :type/Time})]
      (is (= ["TIMEFROMPARTS(DATEPART(hour, \"test_col\"), 0, 0, 0, 0)"]
             (sql.qp/format-honeysql :sqlserver (sql.qp/date :sqlserver :hour expr)))))))

(deftest relative-datetime-against-datetimeoffset-uses-report-timezone-test
  (testing (str "When a `:relative-datetime` filter value is compared against a `datetimeoffset` column, the value "
                "must be tagged with the report timezone. Otherwise SQL Server implicitly treats the naive "
                "`datetime2` result as offset +00:00 during the comparison, shifting the filter window by the "
                "report tz offset (#78612).")
    (driver/with-driver :sqlserver
      (qp.test-util/with-report-timezone-id! "Pacific/Auckland"
        (let [today    [:relative-datetime {:lib/uuid (str (random-uuid))} 0 :day]
              tomorrow [:relative-datetime {:lib/uuid (str (random-uuid))} 1 :day]]
          (testing "datetimeoffset LHS: RHS is wrapped in AT TIME ZONE '<report-tz-windows-name>'"
            (binding [sql.qp/*parent-honeysql-col-type-info* {:database-type  "datetimeoffset"
                                                              :effective-type :type/DateTimeWithZoneOffset}]
              (is (= [(str "(CAST(DATEFROMPARTS(YEAR(GETDATE()), MONTH(GETDATE()), DAY(GETDATE())) AS datetime2)"
                           " AT TIME ZONE 'New Zealand Standard Time')")]
                     (sql.qp/format-honeysql :sqlserver (sql.qp/->honeysql :sqlserver today))))
              (is (= [(str "(CAST(DATEFROMPARTS(YEAR(DATEADD(day, 1, GETDATE())),"
                           " MONTH(DATEADD(day, 1, GETDATE())),"
                           " DAY(DATEADD(day, 1, GETDATE()))) AS datetime2)"
                           " AT TIME ZONE 'New Zealand Standard Time')")]
                     (sql.qp/format-honeysql :sqlserver (sql.qp/->honeysql :sqlserver tomorrow))))))
          (testing "plain datetime2 LHS: RHS is unchanged (no AT TIME ZONE wrap)"
            (binding [sql.qp/*parent-honeysql-col-type-info* {:database-type  "datetime2"
                                                              :effective-type :type/DateTime}]
              (is (= ["CAST(DATEFROMPARTS(YEAR(GETDATE()), MONTH(GETDATE()), DAY(GETDATE())) AS datetime2)"]
                     (sql.qp/format-honeysql :sqlserver (sql.qp/->honeysql :sqlserver today))))))))
      (testing "with no report timezone set, RHS is unchanged even for a datetimeoffset LHS (nothing to attach)"
        (qp.test-util/with-report-timezone-id! nil
          (binding [sql.qp/*parent-honeysql-col-type-info* {:database-type  "datetimeoffset"
                                                            :effective-type :type/DateTimeWithZoneOffset}]
            (is (= ["CAST(DATEFROMPARTS(YEAR(GETDATE()), MONTH(GETDATE()), DAY(GETDATE())) AS datetime2)"]
                   (sql.qp/format-honeysql
                    :sqlserver
                    (sql.qp/->honeysql :sqlserver
                                       [:relative-datetime {:lib/uuid (str (random-uuid))} 0 :day]))))))))))

(deftest absolute-datetime-against-datetimeoffset-uses-report-timezone-test
  (testing (str "`:absolute-datetime` filter values compared against a `datetimeoffset` column suffer the same "
                "class of bug as `:relative-datetime` (#78612): a naive `datetime2` RHS is silently treated as "
                "offset +00:00 during the comparison. Attach the report timezone to the naive literal.")
    (driver/with-driver :sqlserver
      (let [today [:absolute-datetime {:lib/uuid (str (random-uuid))} (t/local-date 2026 8 2) :day]]
        (qp.test-util/with-report-timezone-id! "Pacific/Auckland"
          (testing "datetimeoffset LHS: RHS is wrapped in AT TIME ZONE '<report-tz-windows-name>'"
            (binding [sql.qp/*parent-honeysql-col-type-info* {:database-type  "datetimeoffset"
                                                              :effective-type :type/DateTimeWithZoneOffset}]
              (is (= [(str "(CAST(DATEFROMPARTS(YEAR(?), MONTH(?), DAY(?)) AS datetime2)"
                           " AT TIME ZONE 'New Zealand Standard Time')")
                      (t/local-date 2026 8 2)
                      (t/local-date 2026 8 2)
                      (t/local-date 2026 8 2)]
                     (sql.qp/format-honeysql :sqlserver (sql.qp/->honeysql :sqlserver today))))))
          (testing "plain datetime2 LHS: RHS is unchanged (no AT TIME ZONE wrap)"
            (binding [sql.qp/*parent-honeysql-col-type-info* {:database-type  "datetime2"
                                                              :effective-type :type/DateTime}]
              (is (= ["CAST(DATEFROMPARTS(YEAR(?), MONTH(?), DAY(?)) AS datetime2)"
                      (t/local-date 2026 8 2)
                      (t/local-date 2026 8 2)
                      (t/local-date 2026 8 2)]
                     (sql.qp/format-honeysql :sqlserver (sql.qp/->honeysql :sqlserver today)))))))
        (testing "with no report timezone set, RHS is unchanged even for a datetimeoffset LHS (nothing to attach)"
          (qp.test-util/with-report-timezone-id! nil
            (binding [sql.qp/*parent-honeysql-col-type-info* {:database-type  "datetimeoffset"
                                                              :effective-type :type/DateTimeWithZoneOffset}]
              (is (= ["CAST(DATEFROMPARTS(YEAR(?), MONTH(?), DAY(?)) AS datetime2)"
                      (t/local-date 2026 8 2)
                      (t/local-date 2026 8 2)
                      (t/local-date 2026 8 2)]
                     (sql.qp/format-honeysql :sqlserver (sql.qp/->honeysql :sqlserver today)))))))))))

(deftest ^:parallel fix-order-bys-test
  (testing "Remove order-by from joins"
    (let [original [{:joins [{:alias  "C3"
                              :stages [{:source-table 1
                                        :order-by     [[:asc [:field 2 nil]]]}]}
                             {:alias  "C4"
                              :stages [{:source-table 1
                                        :order-by     [[:asc [:field 2 nil]]]
                                        :limit        10}]}]}]
          expected [{:joins [{:alias  "C3"
                              :stages [{:source-table 1}]}
                             {:alias  "C4"
                              :stages [{:source-table 1
                                        :order-by     [[:asc [:field 2 nil]]]
                                        :limit        10}]}]}]]
      (is (= expected
             (#'sqlserver/fix-order-bys original false)))
      (testing "Inside a non-final stage"
        (is (= (conj expected {})
               (#'sqlserver/fix-order-bys (conj original {}) false)))))))

(deftest ^:parallel fix-order-bys-test-2
  (testing "Add limit for non-final stage order bys"
    (mt/$ids nil
      (let [original {:source-table 1
                      :order-by     [[:asc 2]]}]
        (testing "Final stage -- don't do anything"
          (is (= original
                 (first (#'sqlserver/fix-order-bys [original] false)))))
        (testing "Non-final stage -- add `:limit`"
          (is (= [(assoc original :limit driver-api/absolute-max-results)
                  {}]
                 (#'sqlserver/fix-order-bys [original {}] false))))
        (testing "Nested non-final stages -- add `:limit` at both levels"
          (is (= [(assoc original :limit driver-api/absolute-max-results)
                  {:order-by [[:asc [:field 1]]]
                   :limit    driver-api/absolute-max-results}
                  {}]
                 (#'sqlserver/fix-order-bys [original
                                             {:order-by [[:asc [:field 1]]]}
                                             {}]
                                            false))))
        (testing "Non-final stage inside join -- add `:limit`"
          (is (= [{:joins [{:stages [(assoc original :limit driver-api/absolute-max-results)
                                     {}]}]}]
                 (#'sqlserver/fix-order-bys
                  [{:joins [{:stages [original {}]}]}]
                  false))))))))

;;; -------------------------------------------------- VARCHAR(MAX) --------------------------------------------------

(defn- a-gene
  "Really long string representing a gene like \"GGAGCACCTCCACAAGTGCAGGCTATCCTGTCGAGTAAGGCCT...\""
  []
  (apply str (repeatedly 1000 (partial rand-nth [\A \G \C \T]))))

(mt/defdataset ^:private genetic-data
  [["genetic-data"
    [{:field-name "gene", :base-type {:native "VARCHAR(MAX)"}, :effective-type :type/Text}]
    [[(a-gene)]]]])

(deftest ^:parallel clobs-should-come-back-as-text-test
  (mt/test-driver :sqlserver
    (testing "Make sure something long doesn't come back as some weird type like `ClobImpl`"
      (is (= [[1 (-> genetic-data :table-definitions first :rows ffirst)]]
             (-> (mt/dataset genetic-data (mt/run-mbql-query genetic-data))
                 mt/rows
                 mt/obj->json->obj)))))) ; convert to JSON + back so the Clob gets stringified

(deftest ^:parallel connection-spec-test
  (testing "Test that additional connection string options work (#5296)"
    (is (= {:applicationName    (format
                                 "Metabase %s [%s]"
                                 (or (:tag config/mb-version-info) "")
                                 config/local-process-uuid)
            :database           "birddb"
            :encrypt            false
            :loginTimeout       10
            :password           "toucans"
            :port               1433
            :sendTimeAsDatetime false
            :subname            "//localhost;trustServerCertificate=false"
            :subprotocol        "sqlserver"
            :user               "cam"}
           (sql-jdbc.conn/connection-details->spec :sqlserver
                                                   {:user               "cam"
                                                    :password           "toucans"
                                                    :db                 "birddb"
                                                    :host               "localhost"
                                                    :port               1433
                                                    :additional-options "trustServerCertificate=false"}))))
  (testing "instanceName is omitted when no instance is supplied — mssql-jdbc treats an empty string as a named instance, which breaks Microsoft Fabric and Synapse serverless endpoints (#81270)"
    (doseq [instance [nil "" "   "]]
      (testing (pr-str instance)
        (is (not (contains? (sql-jdbc.conn/connection-details->spec :sqlserver
                                                                    {:user "cam", :password "toucans", :db "birddb",
                                                                     :host "localhost", :port 1433, :instance instance})
                            :instanceName))))))
  (testing "instanceName is passed through when the user supplies one"
    (is (= "MYINSTANCE"
           (:instanceName (sql-jdbc.conn/connection-details->spec :sqlserver
                                                                  {:user "cam", :password "toucans", :db "birddb",
                                                                   :host "localhost", :instance "MYINSTANCE"}))))))

(deftest ^:parallel connection-spec-sql-auth-mode-test
  (testing "auth-mode 'sql' (explicit or missing) → traditional user/password login, no :authentication key"
    (doseq [details [{:auth-mode "sql", :user "cam", :password "toucans", :db "birddb", :host "localhost"}
                     ;; missing :auth-mode simulates legacy connections saved before the auth-mode field existed
                     {:user "cam", :password "toucans", :db "birddb", :host "localhost"}]]
      (testing (str "details = " (pr-str details))
        (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver details)]
          (is (= "cam" (:user spec)))
          (is (= "toucans" (:password spec)))
          (is (not (contains? spec :authentication))))))))

(deftest ^:parallel connection-spec-ad-service-principal-test
  (testing "auth-mode 'ad-service-principal' → ActiveDirectoryServicePrincipal, principal id in :user, secret in :password"
    (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver
                                                       {:auth-mode        "ad-service-principal"
                                                        :ad-client-id     "4e027ad8-5e10-4e05-b5a6-c071b9b61b37"
                                                        :ad-client-secret "the-secret"
                                                        :host             "sql.example.com"
                                                        :db               "metabase_test"})]
      (is (= "ActiveDirectoryServicePrincipal"      (:authentication spec)))
      (is (= "4e027ad8-5e10-4e05-b5a6-c071b9b61b37" (:user spec)))
      (is (= "the-secret"                           (:password spec))))))

(deftest ^:parallel connection-spec-ad-service-principal-certificate-embedded-key-test
  (testing "auth-mode 'ad-service-principal-certificate': cert with embedded key, cert password goes in :password"
    (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver
                                                       {:auth-mode                             "ad-service-principal-certificate"
                                                        :ad-client-id                          "4e027ad8-5e10-4e05-b5a6-c071b9b61b37"
                                                        :ad-client-certificate-value           "cert-bytes"
                                                        :ad-client-certificate-password-value  "cert-pw"
                                                        :host                                  "sql.example.com"
                                                        :db                                    "metabase_test"})]
      (is (= "ActiveDirectoryServicePrincipalCertificate" (:authentication spec)))
      (is (= "4e027ad8-5e10-4e05-b5a6-c071b9b61b37"       (:user spec)))
      (is (instance? java.io.File (:clientCertificate spec)))
      (is (= "cert-pw" (:password spec)))
      (is (not (contains? spec :clientKey)))
      (is (not (contains? spec :clientKeyPassword))))))

(deftest ^:parallel connection-spec-ad-service-principal-certificate-separate-key-test
  (testing "auth-mode 'ad-service-principal-certificate': cert + separate encrypted key file → :clientKey + :clientKeyPassword"
    (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver
                                                       {:auth-mode                             "ad-service-principal-certificate"
                                                        :ad-client-id                          "4e027ad8-5e10-4e05-b5a6-c071b9b61b37"
                                                        :ad-client-certificate-value           "cert-bytes"
                                                        :ad-client-certificate-password-value  "cert-pw"
                                                        :ad-client-key-value                   "key-bytes"
                                                        :ad-client-key-password-value          "key-pw"
                                                        :host                                  "sql.example.com"
                                                        :db                                    "metabase_test"})]
      (is (instance? java.io.File (:clientCertificate spec)))
      (is (= "cert-pw" (:password spec)))
      (is (instance? java.io.File (:clientKey spec)))
      (is (= "key-pw"  (:clientKeyPassword spec))))))

(deftest ^:parallel connection-spec-ad-managed-identity-user-assigned-test
  (testing "auth-mode 'ad-managed-identity' with :ad-managed-identity-client-id → ActiveDirectoryManagedIdentity, MI id in :user"
    (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver
                                                       {:auth-mode                     "ad-managed-identity"
                                                        :ad-managed-identity-client-id "4e027ad8-5e10-4e05-b5a6-c071b9b61b37"
                                                        :host                          "sql.example.com"
                                                        :db                            "metabase_test"})]
      (is (= "ActiveDirectoryManagedIdentity"       (:authentication spec)))
      (is (= "4e027ad8-5e10-4e05-b5a6-c071b9b61b37" (:user spec))))))

(deftest ^:parallel connection-spec-ad-managed-identity-default-test
  (testing "auth-mode 'ad-managed-identity' with blank/missing :ad-managed-identity-client-id → default identity, no :user"
    (doseq [mi-client-id [nil "" "   "]]
      (testing (str ":ad-managed-identity-client-id = " (pr-str mi-client-id))
        (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver
                                                           {:auth-mode                     "ad-managed-identity"
                                                            :ad-managed-identity-client-id mi-client-id
                                                            :host                          "sql.example.com"
                                                            :db                            "metabase_test"})]
          (is (= "ActiveDirectoryManagedIdentity" (:authentication spec)))
          (is (not (contains? spec :user))))))))

(deftest ^:parallel connection-spec-ad-managed-identity-hosted-rejected-test
  (testing "auth-mode 'ad-managed-identity' is rejected on Metabase Cloud (ambient Azure identity, not available on AWS hosts)"
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (doseq [[label details] [["default identity"       {:auth-mode "ad-managed-identity"
                                                          :host      "sql.example.com"
                                                          :db        "metabase_test"}]
                               ["user-assigned identity" {:auth-mode                     "ad-managed-identity"
                                                          :ad-managed-identity-client-id "4e027ad8-5e10-4e05-b5a6-c071b9b61b37"
                                                          :host                          "sql.example.com"
                                                          :db                            "metabase_test"}]]]
        (testing label
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"not available on Metabase Cloud"
               (sql-jdbc.conn/connection-details->spec :sqlserver details)))))))
  (testing "Off Metabase Cloud, ad-managed-identity continues to work."
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
      (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver
                                                         {:auth-mode "ad-managed-identity"
                                                          :host      "sql.example.com"
                                                          :db        "metabase_test"})]
        (is (= "ActiveDirectoryManagedIdentity" (:authentication spec)))))))

(deftest ^:parallel auth-mode-options-hidden-when-hosted-test
  (let [auth-mode-values
        (fn [] (->> (:details-fields (:sqlserver (driver.u/available-drivers-info)))
                    (m/find-first #(= "auth-mode" (:name %)))
                    :options
                    (mapv :value)))]
    (testing "On Metabase Cloud, ad-managed-identity is stripped from the auth-mode select."
      (mt/with-premium-features #{:hosting}
        (is (= ["sql" "ad-service-principal" "ad-service-principal-certificate"]
               (auth-mode-values)))))
    (testing "Off Metabase Cloud, every auth-mode option is offered."
      (mt/with-premium-features #{}
        (is (= ["sql" "ad-service-principal" "ad-service-principal-certificate" "ad-managed-identity"]
               (auth-mode-values)))))))

(deftest ^:parallel reject-inherited-disallowed-parameters-in-host-test
  (mt/test-driver :sqlserver
    (testing "parameters every SQL-JDBC driver disallows are refused in `host` too"
      (are [bad-option] (thrown-with-msg? clojure.lang.ExceptionInfo
                                          #"Potentially dangerous keys in connection details"
                                          (driver/validate-db-details! :sqlserver {:host (str "sql.example.com;" bad-option)
                                                                                   :db   "db"}))
        "hostnameverifier=bad.Verifier"
        "sslfactory=bad.Factory"
        "loggerFile=/tmp/x"))))

(deftest ^:parallel reject-details-with-dangerous-additional-options-test
  (mt/test-driver :sqlserver
    (let [details (:details (mt/db))]
      (testing "db details with potentially dangerous additional options are rejected"
        (are [bad-option] (let [bad-opts-details (assoc details :additional-options bad-option)
                                bad-host-details (update details :host str ";" bad-option)]
                            (is (thrown-with-msg? java.lang.Exception
                                                  #"Potentially dangerous keys in additional options"
                                                  (driver/can-connect? :sqlserver bad-opts-details)))
                            (is (thrown-with-msg? java.lang.Exception
                                                  #"Potentially dangerous keys in connection details"
                                                  (driver/can-connect? :sqlserver bad-host-details))))
          "socketFactoryClass=bad.Factory"
          "socketFactoryConstructorArg=bad"
          "trustManagerClass=bad.TrustManager"
          "trustManagerConstructorArg=/etc/passwd"
          "accessTokenCallbackClass=bad.Callback"
          "socketfactoryclass=bad.Factory"
          "SOCKETFACTORYCLASS=bad.Factory"
          "socketFactoryClass=bad.Factory;socketFactoryConstructorArg=bad"
          "socketFactoryClass=bad.Factory;trustServerCertificate=false"
          "trustServerCertificate=false;socketFactoryClass=bad.Factory"))
      (testing "db details without potentially dangerous options are accepted"
        (are [options] (let [details (assoc details :additional-options options)]
                         (is (true? (driver/can-connect? :sqlserver details))))
          nil
          ""
          " "
          "trustServerCertificate=false"
          "trustStore=/path/to/store;trustStorePassword=password;trustStoreType=pkcs12")))))

(deftest ^:parallel validate-db-details-inherits-shared-denylist-test
  (testing "SQL Server also inherits the shared SQL-JDBC denylist, not just its own keys"
    (doseq [opt ["socketFactory=evil.Factory"   ; shared list, distinct from sqlserver's socketFactoryClass
                 "sslfactory=evil.Factory"
                 "dnsResolver=evil.Resolver"
                 "queryInterceptors=evil.Interceptor"]]
      (testing opt
        (is (thrown-with-msg?
             java.lang.Exception #"[Dd]angerous keys"
             (driver/validate-db-details! :sqlserver {:additional-options opt}))))))
  (testing "sqlserver's own denylist keys are still rejected"
    (doseq [opt ["socketFactoryClass=evil.Factory"
                 "accessTokenCallbackClass=evil.Callback"]]
      (testing opt
        (is (thrown-with-msg?
             java.lang.Exception #"[Dd]angerous keys"
             (driver/validate-db-details! :sqlserver {:additional-options opt})))))))

(deftest ^:parallel add-max-results-limit-test
  (mt/test-driver :sqlserver
    (testing (str "SQL Server doesn't let you use ORDER BY in nested SELECTs unless you also specify a TOP (their "
                  "equivalent of LIMIT). Make sure we add a max-results LIMIT to the nested query")
      (is (= {:query ["WITH \"__mb_stage_0\" AS ("
                      "  SELECT"
                      "    TOP(1048575) \"dbo\".\"venues\".\"name\" AS \"name\""
                      "  FROM"
                      "    \"dbo\".\"venues\""
                      "  ORDER BY"
                      "    \"dbo\".\"venues\".\"id\" ASC"
                      ")"
                      "SELECT"
                      "  TOP(1048575) \"__mb_source\".\"name\" AS \"name\""
                      "FROM"
                      "  \"__mb_stage_0\" AS \"__mb_source\""]
              :params nil}
             (-> (mt/mbql-query venues
                   {:source-query {:source-table $$venues
                                   :fields       [$name]
                                   :order-by     [[:asc $id]]}})
                 qp.compile/compile
                 (update :query #(str/split-lines (driver/prettify-native-form :sqlserver %)))))))))

(deftest ^:parallel preserve-existing-top-clauses
  (mt/test-driver :sqlserver
    (testing (str "make sure when adding TOP clauses to make ORDER BY work we don't stomp over any explicit TOP "
                  "clauses that may have been set in the query")
      (is (= {:query  ["WITH \"__mb_stage_0\" AS ("
                       "  SELECT"
                       "    TOP(20) \"dbo\".\"venues\".\"name\" AS \"name\""
                       "  FROM"
                       "    \"dbo\".\"venues\""
                       "  ORDER BY"
                       "    \"dbo\".\"venues\".\"id\" ASC"
                       ")"
                       "SELECT"
                       "  TOP(10) \"__mb_source\".\"name\" AS \"name\""
                       "FROM"
                       "  \"__mb_stage_0\" AS \"__mb_source\""]
              :params nil}
             (-> (qp.compile/compile
                  (mt/mbql-query venues
                    {:source-query {:source-table $$venues
                                    :fields       [$name]
                                    :order-by     [[:asc $id]]
                                    :limit        20}
                     :limit        10}))
                 (update :query #(str/split-lines (driver/prettify-native-form :sqlserver %)))))))))

(deftest ^:parallel dont-add-top-clauses-for-top-level-test
  (mt/test-driver :sqlserver
    (testing (str "We don't need to add TOP clauses for top-level order by. Normally we always add one anyway because "
                  "of the max-results stuff, but make sure our impl doesn't add one when it's not in the source MBQL")
      ;; in order to actually see how things would work without the implicit max-results limit added we'll preprocess
      ;; the query, strip off the `:limit` that got added, and then feed it back to the QP where we left off
      (let [preprocessed (-> (mt/mbql-query venues
                               {:source-query {:source-table $$venues
                                               :fields       [$name]
                                               :order-by     [[:asc $id]]}
                                :order-by     [[:asc $id]]})
                             qp.preprocess/preprocess
                             (lib/limit nil))]
        (mt/with-metadata-provider (mt/id)
          (is (= {:query  ["WITH \"__mb_stage_0\" AS ("
                           "  SELECT"
                           "    TOP(1048575) \"dbo\".\"venues\".\"name\" AS \"name\""
                           "  FROM"
                           "    \"dbo\".\"venues\""
                           "  ORDER BY"
                           "    \"dbo\".\"venues\".\"id\" ASC"
                           ")"
                           "SELECT"
                           "  \"__mb_source\".\"name\" AS \"name\""
                           "FROM"
                           "  \"__mb_stage_0\" AS \"__mb_source\""
                           "ORDER BY"
                           "  \"__mb_source\".\"id\" ASC"]
                  :params nil}
                 (-> (driver/mbql->native :sqlserver preprocessed)
                     (update :query (fn [sql]
                                      (str/split-lines (driver/prettify-native-form :sqlserver sql))))))))))))

(deftest ^:parallel max-results-should-actually-work-test
  (mt/test-driver :sqlserver
    (testing "ok, generating all that SQL above is nice, but let's make sure our queries actually work!"
      (is (= [["Red Medicine"]
              ["Stout Burgers & Beers"]
              ["The Apple Pan"]]
             (mt/rows
              (qp/process-query
               (mt/mbql-query venues
                 {:source-query {:source-table $$venues
                                 :fields       [$name]
                                 :order-by     [[:asc $id]]
                                 :limit        5}
                  :limit        3}))))))))

(deftest ^:parallel page-adds-order-by-when-none-present-test
  (testing "Regression for #81988."
    (testing "no existing ORDER BY -> synthetic ORDER BY (SELECT NULL) added"
      (is (= {:order-by [[{:select [nil]}]]
              :offset   [:inline 0]
              :fetch    [:inline 200]}
             (sql.qp/apply-top-level-clause :sqlserver :page {}
                                            {:page {:page 1 :items 200}}))))
    (testing "existing ORDER BY preserved"
      (let [existing-order-by [[[:field "id" nil] :asc]]]
        (is (= {:order-by existing-order-by
                :offset   [:inline 0]
                :fetch    [:inline 200]}
               (sql.qp/apply-top-level-clause :sqlserver :page
                                              {:order-by existing-order-by}
                                              {:page {:page 1 :items 200}})))))
    (testing "later pages compute OFFSET from (page - 1) * items"
      (is (= {:order-by [[{:select [nil]}]]
              :offset   [:inline 400]
              :fetch    [:inline 200]}
             (sql.qp/apply-top-level-clause :sqlserver :page {}
                                            {:page {:page 3 :items 200}}))))))

(deftest ^:parallel locale-bucketing-test
  (mt/test-driver :sqlserver
    (testing (str "Make sure datetime bucketing functions work properly with languages that format dates like "
                  "yyyy-dd-MM instead of yyyy-MM-dd (i.e. not American English) (#9057)")
      ;; we're doing things here with low-level calls to HoneySQL (emulating what the QP does) instead of using normal
      ;; QP pathways because `SET LANGUAGE` doesn't seem to persist to subsequent executions so to test that things
      ;; are working we need to add to in from of the query we're trying to check
      (sql-jdbc.execute/do-with-connection-with-options
       :sqlserver
       (mt/id)
       {:session-timezone (qp.timezone/report-timezone-id-if-supported :sqlserver (mt/db))}
       (fn [^java.sql.Connection conn]
         (.setAutoCommit conn false)
         (try
           (doseq [[sql & params] [["DROP TABLE IF EXISTS temp;"]
                                   ["CREATE TABLE temp (d DATETIME2);"]
                                   ["INSERT INTO temp (d) VALUES (?)" #t "2019-02-08T00:00:00Z"]
                                   ["SET LANGUAGE Italian;"]]]
             (with-open [stmt (sql-jdbc.execute/prepared-statement :sqlserver conn sql params)]
               (.execute stmt)))
           (let [[sql & params] (sql/format {:select [[(sql.qp/date :sqlserver :month :temp.d) :my-date]]
                                             :from   [:temp]}
                                            :dialect :ansi, :allow-dashed-names? true)]
             (with-open [stmt (sql-jdbc.execute/prepared-statement :sqlserver conn sql params)
                         rs   (sql-jdbc.execute/execute-prepared-statement! :sqlserver stmt)]
               (let [row-thunk (sql-jdbc.execute/row-thunk :sqlserver rs (.getMetaData rs))]
                 (is (= [#t "2019-02-01T00:00:00"]
                        (row-thunk))))))
           ;; rollback transaction so `temp` table gets discarded
           (finally
             (.rollback conn))))))))

(deftest ^:parallel locale-week-test
  (mt/test-driver :sqlserver
    (testing "Make sure aggregating by week starts weeks on the appropriate day regardless of the value of DATEFIRST"
      ;; we're manually sending sql to the database instead of using process-query because setting DATEFIRST doesn't
      ;; persist otherwise
      (sql-jdbc.execute/do-with-connection-with-options
       :sqlserver
       (mt/id)
       {:session-timezone (qp.timezone/report-timezone-id-if-supported :sqlserver (mt/db))}
       (fn [^java.sql.Connection conn]
         (doseq [datefirst (range 1 8)]
           (binding [driver.common/*start-of-week* :sunday]
             (let [{:keys [query params]} (qp.compile/compile (mt/mbql-query users
                                                                {:aggregation [["count"]]
                                                                 :breakout [!week.last_login]
                                                                 :filter [:= $name "Plato Yeshua"]}))
                   sql (format "SET DATEFIRST %d; %s" datefirst query)]
               (with-open [stmt (sql-jdbc.execute/prepared-statement :sqlserver conn sql params)
                           rs   (sql-jdbc.execute/execute-prepared-statement! :sqlserver stmt)]
                 (let [row-thunk (sql-jdbc.execute/row-thunk :sqlserver rs (.getMetaData rs))
                       row (row-thunk)]
                   (is (= [#t "2014-03-30T00:00" 1]
                          row))))))))))))

(deftest ^:parallel locale-day-of-week-test
  (mt/test-driver :sqlserver
    (testing "Make sure aggregating by day of week starts weeks on the appropriate day regardless of the value of
    DATEFIRST"
      ;; we're manually sending sql to the database instead of using process-query because setting DATEFIRST doesn't
      ;; persist otherwise
      (sql-jdbc.execute/do-with-connection-with-options
       :sqlserver
       (mt/id)
       {:session-timezone (qp.timezone/report-timezone-id-if-supported :sqlserver (mt/db))}
       (fn [^java.sql.Connection conn]
         (doseq [datefirst (range 1 8)]
           (binding [driver.common/*start-of-week* :sunday]
             (let [{:keys [query params]} (qp.compile/compile (mt/mbql-query users
                                                                {:aggregation [["count"]]
                                                                 :breakout [!day-of-week.last_login]
                                                                 :filter [:= $name "Plato Yeshua"]}))
                   sql (format "SET DATEFIRST %d; %s" datefirst query)]
               (with-open [stmt (sql-jdbc.execute/prepared-statement :sqlserver conn sql params)
                           rs   (sql-jdbc.execute/execute-prepared-statement! :sqlserver stmt)]
                 (let [row-thunk (sql-jdbc.execute/row-thunk :sqlserver rs (.getMetaData rs))
                       row (row-thunk)]
                   (is (= [3 1]
                          row))))))))))))

(deftest ^:parallel inline-value-test
  (mt/test-driver :sqlserver
    (let [date (t/local-date 2019 11 5)
          time (t/local-time 19 27)]
      ;; various types should come out the same as they went in (1 value per tuple) or something functionally
      ;; equivalent (2 values)
      (doseq [[t expected] [[date]
                            [time]
                            [(t/local-date-time date time)]
                            ;; SQL server doesn't support OffsetTime, so we should convert it to UTC and then to a
                            ;; LocalTime (?)
                            [(t/offset-time time (t/zone-offset -8)) (t/local-time 3 27)]
                            [(t/offset-date-time (t/local-date-time date time) (t/zone-offset -8))]
                            ;; since SQL Server doesn't support timezone IDs it should be converted to an offset in
                            ;; the literal
                            [(t/zoned-date-time  date time (t/zone-id "America/Los_Angeles"))
                             (t/offset-date-time (t/local-date-time date time) (t/zone-offset -8))]]]
        (let [expected (or expected t)]
          ;; pr renders the value into the testing label via with-out-str; nothing hits the console
          #_{:clj-kondo/ignore [:discouraged-var]}
          (testing (format "Convert %s to SQL literal" (colorize/magenta (with-out-str (pr t))))
            (let [sql (format "SELECT %s AS t;" (sql.qp/inline-value :sqlserver t))]
              (sql-jdbc.execute/do-with-connection-with-options
               :sqlserver
               (mt/id)
               nil
               (fn [^java.sql.Connection conn]
                 (with-open [stmt (sql-jdbc.execute/prepared-statement :sqlserver conn sql nil)
                             rs   (sql-jdbc.execute/execute-prepared-statement! :sqlserver stmt)]
                   (let [row-thunk (sql-jdbc.execute/row-thunk :sqlserver rs (.getMetaData rs))]
                     (is (= [expected]
                            (row-thunk))
                         (format "SQL %s should return %s" (colorize/blue (pr-str sql)) (colorize/green expected))))))))))))))

(defn- pretty-sql [s]
  (as-> s s
    (str/replace s #"\"" "")
    (driver/prettify-native-form :sqlserver s)
    (str/split-lines s)))

(deftest ^:parallel optimal-filter-clauses-test
  (mt/test-driver :sqlserver
    (testing "Should use efficient functions like year() for date bucketing (#9934)"
      (letfn [(query-with-bucketing [unit]
                (let [mp    (mt/metadata-provider)
                      date  (lib.metadata/field mp (mt/id :checkins :date))]
                  (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib/with-temporal-bucket date (keyword unit))))))]
        (doseq [[unit {:keys [expected-sql expected-rows]}]
                {"year"
                 {:expected-sql
                  ["SELECT"
                   "  DATEFROMPARTS(YEAR(dbo.checkins.date), 1, 1) AS date,"
                   "  COUNT(*) AS count"
                   "FROM"
                   "  dbo.checkins"
                   "GROUP BY"
                   "  YEAR(dbo.checkins.date)"
                   "ORDER BY"
                   "  YEAR(dbo.checkins.date) ASC"]

                  :expected-rows
                  [["2013-01-01T00:00:00Z" 235]
                   ["2014-01-01T00:00:00Z" 498]
                   ["2015-01-01T00:00:00Z" 267]]}

                 "month"
                 {:expected-sql
                  ["SELECT"
                   "  DATEFROMPARTS("
                   "    YEAR(dbo.checkins.date),"
                   "    MONTH(dbo.checkins.date),"
                   "    1"
                   "  ) AS date,"
                   "  COUNT(*) AS count"
                   "FROM"
                   "  dbo.checkins"
                   "GROUP BY"
                   "  YEAR(dbo.checkins.date),"
                   "  MONTH(dbo.checkins.date)"
                   "ORDER BY"
                   "  YEAR(dbo.checkins.date) ASC,"
                   "  MONTH(dbo.checkins.date) ASC"]

                  :expected-rows
                  [["2013-01-01T00:00:00Z" 8]
                   ["2013-02-01T00:00:00Z" 11]
                   ["2013-03-01T00:00:00Z" 21]
                   ["2013-04-01T00:00:00Z" 26]
                   ["2013-05-01T00:00:00Z" 23]]}

                 "day"
                 {:expected-sql
                  ["SELECT"
                   "  DATEFROMPARTS("
                   "    YEAR(dbo.checkins.date),"
                   "    MONTH(dbo.checkins.date),"
                   "    DAY(dbo.checkins.date)"
                   "  ) AS date,"
                   "  COUNT(*) AS count"
                   "FROM"
                   "  dbo.checkins"
                   "GROUP BY"
                   "  YEAR(dbo.checkins.date),"
                   "  MONTH(dbo.checkins.date),"
                   "  DAY(dbo.checkins.date)"
                   "ORDER BY"
                   "  YEAR(dbo.checkins.date) ASC,"
                   "  MONTH(dbo.checkins.date) ASC,"
                   "  DAY(dbo.checkins.date) ASC"]

                  :expected-rows
                  [["2013-01-03T00:00:00Z" 1]
                   ["2013-01-10T00:00:00Z" 1]
                   ["2013-01-19T00:00:00Z" 1]
                   ["2013-01-22T00:00:00Z" 1]
                   ["2013-01-23T00:00:00Z" 1]]}}]
          (testing (format "\nUnit = %s\n" unit)
            (testing "Should generate the correct SQL query"
              (is (= expected-sql
                     (pretty-sql (:query (qp.compile/compile (query-with-bucketing unit)))))))
            (testing "Should still return correct results"
              (is (= expected-rows
                     (take 5 (mt/rows
                              (mt/run-mbql-query checkins
                                {:aggregation [[:count]]
                                 :breakout    [[:field $date {:temporal-unit unit}]]})))))
              (is (= [:type/Date :type/Integer]
                     (->> {:aggregation [[:count]]
                           :breakout    [[:field $date {:temporal-unit unit}]]}
                          (mt/run-mbql-query checkins)
                          :data
                          :results_metadata
                          :columns
                          (map :base_type)))))))))))

(deftest ^:parallel truncated-datetime-still-datetime-test
  (mt/test-driver :sqlserver
    (testing "When truncating a `:type/DateTime` to a date-sized unit, return datetime"
      (letfn [(orders-query-with-bucketing [unit]
                (let [mp         (mt/metadata-provider)
                      created-at (lib.metadata/field mp (mt/id :orders :created_at))]
                  (-> (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib/with-temporal-bucket created-at (keyword unit))))))
              (checkins-query-with-bucketing [unit]
                (let [mp   (mt/metadata-provider)
                      date (lib.metadata/field mp (mt/id :checkins :date))]
                  (-> (lib/query mp (lib.metadata/table mp (mt/id :checkins)))
                      (lib/aggregate (lib/count))
                      (lib/breakout (lib/with-temporal-bucket date (keyword unit))))))]
        (doseq [[unit {:keys [expected-sql expected-rows]}]
                {"year"
                 {:expected-sql
                  ["SELECT"
                   "  CAST("
                   "    DATEFROMPARTS(YEAR(dbo.orders.created_at), 1, 1) AS datetime2"
                   "  ) AS created_at,"
                   "  COUNT(*) AS count"
                   "FROM"
                   "  dbo.orders"
                   "GROUP BY"
                   "  YEAR(dbo.orders.created_at)"
                   "ORDER BY"
                   "  YEAR(dbo.orders.created_at) ASC"]

                  :expected-rows
                  [["2013-01-01T00:00:00Z" 235]
                   ["2014-01-01T00:00:00Z" 498]
                   ["2015-01-01T00:00:00Z" 267]]}

                 "month"
                 {:expected-sql
                  ["SELECT"
                   "  CAST("
                   "    DATEFROMPARTS("
                   "      YEAR(dbo.orders.created_at),"
                   "      MONTH(dbo.orders.created_at),"
                   "      1"
                   "    ) AS datetime2"
                   "  ) AS created_at,"
                   "  COUNT(*) AS count"
                   "FROM"
                   "  dbo.orders"
                   "GROUP BY"
                   "  YEAR(dbo.orders.created_at),"
                   "  MONTH(dbo.orders.created_at)"
                   "ORDER BY"
                   "  YEAR(dbo.orders.created_at) ASC,"
                   "  MONTH(dbo.orders.created_at) ASC"]

                  :expected-rows
                  [["2013-01-01T00:00:00Z" 8]
                   ["2013-02-01T00:00:00Z" 11]
                   ["2013-03-01T00:00:00Z" 21]
                   ["2013-04-01T00:00:00Z" 26]
                   ["2013-05-01T00:00:00Z" 23]]}

                 "day"
                 {:expected-sql
                  ["SELECT"
                   "  CAST("
                   "    DATEFROMPARTS("
                   "      YEAR(dbo.orders.created_at),"
                   "      MONTH(dbo.orders.created_at),"
                   "      DAY(dbo.orders.created_at)"
                   "    ) AS datetime2"
                   "  ) AS created_at,"
                   "  COUNT(*) AS count"
                   "FROM"
                   "  dbo.orders"
                   "GROUP BY"
                   "  YEAR(dbo.orders.created_at),"
                   "  MONTH(dbo.orders.created_at),"
                   "  DAY(dbo.orders.created_at)"
                   "ORDER BY"
                   "  YEAR(dbo.orders.created_at) ASC,"
                   "  MONTH(dbo.orders.created_at) ASC,"
                   "  DAY(dbo.orders.created_at) ASC"]

                  :expected-rows
                  [["2013-01-03T00:00:00Z" 1]
                   ["2013-01-10T00:00:00Z" 1]
                   ["2013-01-19T00:00:00Z" 1]
                   ["2013-01-22T00:00:00Z" 1]
                   ["2013-01-23T00:00:00Z" 1]]}}]
          (testing (format "\nUnit = %s\n" unit)
            (let [orders-query   (orders-query-with-bucketing unit)
                  checkins-query (checkins-query-with-bucketing unit)]
              (testing "Should generate the correct SQL query"
                (is (= expected-sql
                       (pretty-sql (:query (qp.compile/compile orders-query))))))
              (testing "Should still return correct results"
                (is (= expected-rows
                       (take 5 (mt/rows (qp/process-query checkins-query)))))
                (is (= [:type/DateTime :type/Integer]
                       (->> orders-query
                            qp/process-query
                            :data
                            :results_metadata
                            :columns
                            (map :base_type))))))))))))

(deftest ^:parallel top-level-boolean-expressions-test
  (mt/test-driver :sqlserver
    (testing "BIT values like 0 and 1 get converted to equivalent boolean expressions"
      (let [opts {:base-type :type/Boolean :effective-type :type/Boolean}]
        (letfn [(expression-ref [expression-name]
                  [:expression {} expression-name])
                (orders-query [{:keys [expressions fields filters]
                                :or {expressions [["MyTrue" [:value opts true]] ["MyFalse" [:value opts false]]]
                                     fields ["MyTrue"]}}]
                  (let [returned-expression? (fn [[expr-name _]] ((set fields) expr-name))
                        returned-exprs (filter returned-expression? expressions)
                        hidden-exprs (remove returned-expression? expressions)
                        mp    (mt/metadata-provider)
                        query (lib/query mp (lib.metadata/table mp (mt/id :orders)))
                        query (reduce (fn [query [expression-name expression]]
                                        (lib/expression query expression-name (lib/normalize expression)))
                                      query
                                      returned-exprs)
                        query (lib/with-fields query (mapv #(lib/expression-ref query %) fields))
                        query (reduce (fn [query [expr-name expr]]
                                        (lib.expression/expression query -1 expr-name (lib/normalize expr) {:add-to-fields? false}))
                                      query
                                      hidden-exprs)]
                    (-> (reduce #(lib/filter %1 (lib/normalize %2)) query filters) (lib/limit 1))))]
          (doseq [{:keys [desc query expected-sql expected-types expected-rows]}
                  [{:desc "true filter"
                    :query
                    (orders-query {:filters [[:value opts true]]})
                    :expected-sql
                    ["SELECT"
                     "  TOP(1) CAST(1 AS bit) AS MyTrue"
                     "FROM"
                     "  dbo.orders"
                     "WHERE"
                     "  1 = 1"]
                    :expected-types [:type/Boolean]
                    :expected-rows  [[true]]}
                   {:desc "false filter"
                    :query
                    (orders-query {:filters [[:value opts false]]})
                    :expected-sql
                    ["SELECT"
                     "  TOP(1) CAST(1 AS bit) AS MyTrue"
                     "FROM"
                     "  dbo.orders"
                     "WHERE"
                     "  0 = 1"]
                    :expected-types [:type/Boolean]
                    :expected-rows  []}
                   {:desc "not filter"
                    :query
                    (orders-query {:filters [[:not {} [:value opts false]]]})
                    :expected-sql
                    ["SELECT"
                     "  TOP(1) CAST(1 AS bit) AS MyTrue"
                     "FROM"
                     "  dbo.orders"
                     "WHERE"
                     "  NOT (0 = 1)"]
                    :expected-types [:type/Boolean]
                    :expected-rows  [[true]]}
                   {:desc "nested logical operators"
                    :query
                    (orders-query {:filters [[:and {}
                                              [:not {} [:value opts false]]
                                              [:or {} (expression-ref "MyFalse") (expression-ref "MyTrue")]]]})
                    :expected-sql
                    ["SELECT"
                     "  TOP(1) CAST(1 AS bit) AS MyTrue"
                     "FROM"
                     "  dbo.orders"
                     "WHERE"
                     "  NOT (0 = 1)"
                     "  AND ("
                     "    (0 = 1)"
                     "    OR (1 = 1)"
                     "  )"]
                    :expected-types [:type/Boolean]
                    :expected-rows  [[true]]}
                   {:desc "case expression"
                    :query (orders-query
                            {:expressions [["MyTrue" [:value opts true]]
                                           ["MyFalse" [:value opts false]]
                                           ["MyCase" [:case {}
                                                      [[(expression-ref "MyFalse") [:value opts false]]
                                                       [(expression-ref "MyTrue") [:value opts true]]]]]]
                             :fields      ["MyCase" "MyTrue" "MyFalse"]})
                    :expected-sql
                    ["SELECT"
                     "  TOP(1) CASE"
                     "    WHEN 0 = 1 THEN 0"
                     "    WHEN 1 = 1 THEN 1"
                     "  END AS MyCase,"
                     "  CAST(1 AS bit) AS MyTrue,"
                     "  CAST(0 AS bit) AS MyFalse"
                     "FROM"
                     "  dbo.orders"]
                    :expected-types [:type/Integer :type/Boolean :type/Boolean]
                    :expected-rows  [[1 true false]]}
                   ;; only top-level booleans should be transformed; otherwise an expression like 1 = 1 gets compiled
                   ;; to (1 = 1) = (1 = 1)
                   {:desc "non-top-level booleans"
                    :query
                    (orders-query {:filters [[:= {} [:value opts true] [:value opts true]]]})
                    :expected-sql
                    ["SELECT"
                     "  TOP(1) CAST(1 AS bit) AS MyTrue"
                     "FROM"
                     "  dbo.orders"
                     "WHERE"
                     "  1 = 1"]
                    :expected-types [:type/Boolean]
                    :expected-rows  [[true]]}]]
            (testing (format "\n%s\nMBQL query = %s\n" desc query)
              (testing "Should generate the correct SQL query"
                (is (= expected-sql
                       (pretty-sql (:query (qp.compile/compile query))))))
              (testing "Should return correct results"
                (let [result (qp/process-query query)
                      rows (mt/rows result)
                      cols (mt/cols result)
                      results-metadata-cols (-> result :data :results_metadata :columns)]
                  (is (= expected-rows
                         rows))
                  (is (= expected-types
                         (map :base_type cols)))
                  (is (= expected-types
                         (map :base_type results-metadata-cols))))))))))))

(deftest ^:parallel predicate-expression-in-custom-column-test
  (mt/test-driver :sqlserver
    (let [mp    (mt/metadata-provider)
          products (lib.metadata/table mp (mt/id :products))
          id (lib.metadata/field mp (mt/id :products :id))
          price (lib.metadata/field mp (mt/id :products :price))
          category (lib.metadata/field mp (mt/id :products :category))]
      (testing "predicate expression with >"
        (let [query (-> (lib/query mp products)
                        (lib/expression "price_gt60" (lib/> price 60))
                        (lib/limit 5))
              query (lib/with-fields query [id category price (lib/expression-ref query "price_gt60")])]
          (is (= [[1 "Gizmo" 29.46 false]
                  [2 "Doohickey" 70.08 true]
                  [3 "Doohickey" 35.39 false]
                  [4 "Doohickey" 73.99 true]
                  [5 "Gadget" 82.75 true]]
                 (mt/rows (qp/process-query query))))))
      (testing "predicate expression with contains"
        (let [query (-> (lib/query mp products)
                        (lib/expression "contains_get" (lib/contains category "get"))
                        (lib/limit 5))
              query (lib/with-fields query [id category price (lib/expression-ref query "contains_get")])]
          (is (= [[1 "Gizmo" 29.46 false]
                  [2 "Doohickey" 70.08 false]
                  [3 "Doohickey" 35.39 false]
                  [4 "Doohickey" 73.99 false]
                  [5 "Gadget" 82.75 true]]
                 (mt/rows (qp/process-query query))))))
      (testing "predicate expression with not"
        (let [query (-> (lib/query mp products)
                        (lib/expression "not_predicate" (lib/not (lib/> price 60)))
                        (lib/limit 5))
              query (lib/with-fields query [id category price (lib/expression-ref query "not_predicate")])]
          (is (= [[1 "Gizmo" 29.46 true]
                  [2 "Doohickey" 70.08 false]
                  [3 "Doohickey" 35.39 true]
                  [4 "Doohickey" 73.99 false]
                  [5 "Gadget" 82.75 false]]
                 (mt/rows (qp/process-query query))))))
      (testing "predicate expression with or, and a filter"
        (let [query (-> (lib/query mp products)
                        (lib/expression "or_predicate" (lib/or (lib/> price 60) (lib/contains category "get")))
                        (lib/filter (lib/contains category "g"))
                        (lib/limit 5))
              query (lib/with-fields query [id category price (lib/expression-ref query "or_predicate")])]
          (is (= [[1 "Gizmo" 29.46 false]
                  [5 "Gadget" 82.75 true]
                  [9 "Widget" 58.31 true]
                  [10 "Gizmo" 31.79 false]
                  [11 "Gadget" 88.3 true]]
                 (mt/rows (qp/process-query query))))))
      (testing "predicate expression with and, and a filter"
        (let [query (-> (lib/query mp products)
                        (lib/expression "and_predicate" (lib/and (lib/> price 60) (lib/contains category "get")))
                        (lib/filter (lib/contains category "g"))
                        (lib/limit 5))
              query (lib/with-fields query [id category price (lib/expression-ref query "and_predicate")])]
          (is (= [[1 "Gizmo" 29.46 false]
                  [5 "Gadget" 82.75 true]
                  [9 "Widget" 58.31 false]
                  [10 "Gizmo" 31.79 false]
                  [11 "Gadget" 88.3 true]]
                 (mt/rows (qp/process-query query))))))
      (testing "nested predicate expression, and a filter"
        (let [query (-> (lib/query mp products)
                        (lib/expression "nested_predicate" (lib/and (lib/and (lib/> price 30) (lib/< price 60))
                                                                    (lib/or (lib/contains category "wid")
                                                                            (lib/contains category "gad"))))
                        (lib/filter (lib/contains category "g"))
                        (lib/limit 5))
              query (lib/with-fields query [id category price (lib/expression-ref query "nested_predicate")])]
          (is (= [[1 "Gizmo" 29.46 false]
                  [5 "Gadget" 82.75 false]
                  [9 "Widget" 58.31 true]
                  [10 "Gizmo" 31.79 false]
                  [11 "Gadget" 88.3 false]]
                 (mt/rows (qp/process-query query)))))))))

(deftest filter-by-datetime-fields-test
  (mt/test-driver :sqlserver
    (testing "Should match datetime fields even in non-default timezone (#30454)"
      (mt/dataset attempted-murders
        (let [limit 10
              get-query (mt/mbql-query attempts
                          {:fields [$id $datetime]
                           :order-by [[:asc $id]]
                           :limit limit})
              filter-query (mt/mbql-query attempts
                             {:fields [$id $datetime]
                              :filter [:= [:field %attempts.datetime {:base-type :type/DateTime}]]
                              :order-by [[:asc $id]]
                              :limit limit})]
          (doseq [with-tz-setter [#'qp.test-util/do-with-report-timezone-id!
                                  #'test.tz/do-with-system-timezone-id!
                                  #'qp.test-util/do-with-database-timezone-id
                                  #'qp.test-util/do-with-results-timezone-id]
                  timezone ["UTC" "Pacific/Auckland"]]
            (testing (str with-tz-setter " " timezone)
              (with-tz-setter timezone
                (fn []
                  (let [expected-result (-> get-query qp/process-query mt/rows)
                        filter-query (update-in filter-query [:query :filter] into (map second) expected-result)]
                    (mt/with-native-query-testing-context filter-query
                      (is (= expected-result
                             (-> filter-query qp/process-query mt/rows))))))))))))))

(deftest ^:parallel filter-by-datetime-against-localdate-time-test
  (mt/test-driver :sqlserver
    (testing "Filtering datetime fields by localdatetime objects should work"
      (mt/dataset attempted-murders
        (let [tricky-datetime        "2019-11-02T00:14:14.247"
              datetime-string        (-> tricky-datetime
                                         (str/replace #"T" " "))
              datetime-localdatetime (t/local-date-time (u.date/parse tricky-datetime))
              base-query             (qp.store/with-metadata-provider (mt/id)
                                       (first
                                        (sql.qp/format-honeysql
                                         :sqlserver
                                         {:select [:id]
                                          :from   [:attempts]
                                          :where  (sql.qp/->honeysql
                                                   :sqlserver
                                                   [:= {}
                                                    [:field {:lib/uuid (str (random-uuid))} (mt/id :attempts :datetime)]
                                                    (sql.qp/compiled [:raw "?"])])})))]
          (doseq [param [datetime-string datetime-localdatetime]
                  :let  [query [base-query param]]]
            (testing (pr-str query)
              (is (= [{:id 2}]
                     (sql-jdbc.execute/do-with-connection-with-options
                      :sqlserver
                      (mt/id)
                      {}
                      (fn [^java.sql.Connection conn]
                        (next.jdbc/execute! conn query))))))))))))

(deftest ^:parallel db-default-timezone-test
  (mt/test-driver :sqlserver
    (is (= "Z" (str (driver/db-default-timezone :sqlserver (lib.metadata/database (mt/metadata-provider))))))))

(deftest ^:parallel default-database-role-test
  (testing "SQL Server default database role handling"
    (testing "returns role when explicitly configured"
      (let [database {:lib/type :metadata/database
                      :id       1
                      :details {:user "login_user" :role "db_user"}}]
        (is (= "db_user" (driver.sql/default-database-role :sqlserver database)))))
    (testing "returns nil when no role is configured"
      (let [database {:lib/type :metadata/database
                      :id       1
                      :details {:user "login_user"}}]
        (is (nil? (driver.sql/default-database-role :sqlserver database)))))
    (testing "returns nil even when user is 'sa'"
      (let [database {:lib/type :metadata/database
                      :id       1
                      :details {:user "sa"}}]
        (is (nil? (driver.sql/default-database-role :sqlserver database)))))
    (testing "ignores user field and only uses role field"
      (let [database {:lib/type :metadata/database
                      :id       1
                      :details {:user "login_user" :role "impersonation_user"}}]
        (is (= "impersonation_user" (driver.sql/default-database-role :sqlserver database)))))))

(deftest ^:parallel wtf-test
  (driver/with-driver :sqlserver
    (qp.store/with-metadata-provider (mt/id)
      (binding [sql.qp/*inner-query* {:expressions
                                      [[:= {:lib/expression-name "NameEquals"
                                            :lib/uuid            "00000000-0000-0000-0000-000000000000"}
                                        [:field
                                         {:base-type                      :type/Text
                                          :join-alias                     "JoinedCategories"
                                          :lib/uuid                       "00000000-0000-0000-0000-000000000001"
                                          driver-api/qp.add.source-table  "JoinedCategories"
                                          driver-api/qp.add.source-alias  "LiteralString"
                                          driver-api/qp.add.desired-alias "JoinedCategories__LiteralString"}
                                         "LiteralString"]
                                        [:field
                                         {:lib/uuid                       "00000000-0000-0000-0000-000000000002"
                                          driver-api/qp.add.source-table  (mt/id :venues)
                                          driver-api/qp.add.source-alias  "name"
                                          driver-api/qp.add.desired-alias "name"}
                                         (mt/id :venues :name)]]]}]
        (is (= {:where
                [:=
                 [::h2x/identifier :field ["JoinedCategories" "LiteralString"]]
                 [::h2x/typed
                  [::h2x/identifier :field ["dbo" "venues" "name"]]
                  {:database-type "varchar"}]]}
               (sql.qp/apply-top-level-clause
                :sqlserver
                :filters
                {}
                {:filters [[:expression
                            {:base-type :type/Boolean
                             driver-api/qp.add.source-table  driver-api/qp.add.none
                             driver-api/qp.add.desired-alias nil}
                            "NameEquals"]]})))))))

(mt/defdataset ^:private bigint-identity-data
  [["bigint_identity_test"
    [{:field-name "id", :base-type {:native "BIGINT IDENTITY(1,1)"}, :pk? true}
     {:field-name "name", :base-type :type/Text}]
    []]])

(deftest ^:parallel bigint-identity-base-type-test
  (testing "BIGINT IDENTITY columns should sync as :type/BigInteger, not :type/* (#68631)"
    (mt/test-driver :sqlserver
      (mt/dataset bigint-identity-data
        (is (= :type/BigInteger
               (t2/select-one-fn :base_type :model/Field :id (mt/id :bigint_identity_test :id))))))))

(def ^:private udt-alias-db-details
  (delay (mt/dbdef->connection-details :sqlserver :db {:database-name "udt_alias_test"})))

(def ^:private udt-alias-db-ddl
  ["CREATE TYPE dbo.Key10 FROM varchar(10);"
   "CREATE TYPE dbo.Importe FROM numeric(19,2);"
   (str "CREATE TABLE dbo.udt_alias_test ("
        "  id int NOT NULL PRIMARY KEY,"
        "  customer dbo.Key10 NOT NULL,"
        "  amount   dbo.Importe NULL,"
        "  plain    varchar(10) NULL);")])

(defn- create-udt-alias-db! []
  (tx/drop-if-exists-and-create-db! :sqlserver "udt_alias_test")
  (let [spec (sql-jdbc.conn/connection-details->spec :sqlserver @udt-alias-db-details)]
    (doseq [stmt udt-alias-db-ddl]
      (jdbc/execute! spec [stmt] {:transaction? false}))))

(deftest user-defined-type-alias-sync-test
  (testing "UDT aliases (like `CREATE TYPE Key10 FROM varchar(10)`) sync to their underlying base type (#62335)"
    (mt/test-driver :sqlserver
      (create-udt-alias-db!)
      (mt/with-temp [:model/Database database {:engine :sqlserver, :details @udt-alias-db-details}]
        (sync/sync-database! (:id database))
        (let [table-id (t2/select-one-pk :model/Table :db_id (:id database) :name "udt_alias_test")
              fields   (into {} (map (juxt :name identity))
                             (t2/select :model/Field :table_id table-id))]
          (is (=? {:database_type "Key10"   :base_type :type/Text}    (get fields "customer")))
          (is (=? {:database_type "Importe" :base_type :type/Decimal} (get fields "amount")))
          (testing "known base types are untouched"
            (is (=? {:database_type "int"     :base_type :type/Integer} (get fields "id")))
            (is (=? {:database_type "varchar" :base_type :type/Text}    (get fields "plain")))))))))

(deftest ^:parallel type->database-type-test
  (testing "type->database-type multimethod returns correct SQL Server types"
    (are [base-type expected] (= expected (driver/type->database-type :sqlserver base-type))
      :type/Boolean            [:bit]
      :type/Date               [:date]
      :type/DateTime           [:datetime2]
      :type/DateTimeWithTZ     [:datetimeoffset]
      :type/Decimal            [:decimal]
      :type/Float              [:float]
      :type/Integer            [:int]
      :type/Number             [:bigint]
      :type/Text               [[:raw "nvarchar(max)"]]
      :type/Time               [:time]
      :type/UUID               [:uniqueidentifier]))
  (testing ":type/Text must not compile to `text`/`ntext` -- SQL Server rejects those in GROUP BY, ORDER BY,
            and comparisons (\"The text, ntext, and image data types cannot be compared or sorted\")"
    (let [ddl (#'driver.sql-jdbc/create-table!-sql :sqlserver :dbo/t
                                                   [["state" (driver/type->database-type :sqlserver :type/Text)]])]
      (is (re-find #"(?i)nvarchar\(max\)" ddl))
      (is (not (re-find #"(?i)\bn?text\b" ddl))))))

(deftest ^:parallel insert-boolean-values-test
  (testing "SQL Server has no boolean literal -- a bare TRUE/FALSE token parses as an unquoted identifier
            (\"Invalid column name 'TRUE'\") -- so boolean row values must bind as parameters"
    (let [[sql & params] (first (#'driver.sql-jdbc/insert-into!-sqls :sqlserver :dbo/t ["id" "flag"]
                                                                     [[1 true] [2 false]] false))]
      (is (not (re-find #"(?i)\bTRUE\b|\bFALSE\b" sql)))
      (is (= [1 true 2 false] params)))))

(deftest ^:parallel compile-create-temp-table-from-a-set-operation-test
  (mt/test-driver :sqlserver
    (let [compile! (fn [sql]
                     (first (driver/compile-create-temp-table :sqlserver {:table "#mb_test_1" :query {:query sql :params []}})))]
      (testing "a set operation takes the INTO in its first SELECT"
        (is (= "SELECT 1 AS id INTO [#mb_test_1] UNION ALL SELECT 2 AS id"
               (compile! "SELECT 1 AS id UNION ALL SELECT 2 AS id")))
        (is (= "SELECT 1 AS id INTO [#mb_test_1] EXCEPT SELECT 2 AS id INTERSECT SELECT 3"
               (compile! "SELECT 1 AS id EXCEPT SELECT 2 AS id INTERSECT SELECT 3"))))
      (testing "with a WITH clause, which stays in front"
        (is (= "WITH c AS (SELECT 1 AS id) SELECT id INTO [#mb_test_1] FROM c UNION ALL SELECT 2"
               (compile! "WITH c AS (SELECT 1 AS id) SELECT id FROM c UNION ALL SELECT 2"))))
      (testing "each branch's base tables are wrapped, as in a plain SELECT"
        (is (= (str "SELECT id INTO [#mb_test_1] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products"
                    " UNION ALL SELECT id FROM (SELECT * FROM orders UNION ALL SELECT * FROM orders WHERE 1 = 0) AS orders")
               (compile! "SELECT id FROM products UNION ALL SELECT id FROM orders"))))
      (testing "a statement that is not a query is still refused"
        (is (thrown-with-msg? Exception #"must be a SELECT statement"
                              (compile! "UPDATE t SET a = 1"))))
      (testing "with the Macaw parser, a set operation also takes the INTO in its first SELECT"
        (binding [sql-tools.settings/*parser-backend-override* :macaw]
          (is (= "SELECT 1 AS id INTO \"#mb_test_1\" UNION ALL SELECT 2 AS id"
                 (compile! "SELECT 1 AS id UNION ALL SELECT 2 AS id")))
          (is (thrown-with-msg? Exception #"must be a SELECT statement"
                                (compile! "(SELECT 1 AS id) UNION ALL SELECT 2")))))
      (testing "a transform whose query is a set operation compiles the same way"
        (is (= ["SELECT 1 AS id INTO [t] UNION ALL SELECT 2 AS id" nil]
               (driver/compile-transform :sqlserver {:query        {:query "SELECT 1 AS id UNION ALL SELECT 2 AS id"}
                                                     :output-table "t"})))))))

(deftest ^:parallel compile-transform-multi-part-table-name-test
  ;; Compiles text only; needs no SQL Server.
  (testing "a derived table takes one alias, so a multi-part table name is aliased by its table part alone"
    (testing "control: an explicit alias on a four-part name is kept"
      (is (= ["SELECT o.id INTO [out_t] FROM (SELECT * FROM [srv].[erp].[dbo].[orders] UNION ALL SELECT * FROM [srv].[erp].[dbo].[orders] WHERE 1 = 0) AS o" nil]
             (driver/compile-transform :sqlserver {:query        {:query "SELECT o.id FROM [srv].[erp].[dbo].[orders] AS o"}
                                                   :output-table "out_t"}))))
    (testing "control: a bracketed reserved word keeps its brackets"
      (is (= ["SELECT * INTO [out_t] FROM (SELECT * FROM [order] UNION ALL SELECT * FROM [order] WHERE 1 = 0) AS [order]" nil]
             (driver/compile-transform :sqlserver {:query        {:query "SELECT * FROM [order]"}
                                                   :output-table "out_t"}))))
    (testing "a four-part linked-server name"
      (is (= ["SELECT * INTO [out_t] FROM (SELECT * FROM [srv].[erp].[dbo].[orders] UNION ALL SELECT * FROM [srv].[erp].[dbo].[orders] WHERE 1 = 0) AS [orders]" nil]
             (driver/compile-transform :sqlserver {:query        {:query "SELECT * FROM [srv].[erp].[dbo].[orders]"}
                                                   :output-table "out_t"}))))
    (testing "a three-part name"
      (is (= ["SELECT * INTO [out_t] FROM (SELECT * FROM [erp].[dbo].[orders] UNION ALL SELECT * FROM [erp].[dbo].[orders] WHERE 1 = 0) AS [orders]" nil]
             (driver/compile-transform :sqlserver {:query        {:query "SELECT * FROM [erp].[dbo].[orders]"}
                                                   :output-table "out_t"}))))
    (testing "a two-part name"
      (is (= ["SELECT * INTO [out_t] FROM (SELECT * FROM [dbo].[orders] UNION ALL SELECT * FROM [dbo].[orders] WHERE 1 = 0) AS [orders]" nil]
             (driver/compile-transform :sqlserver {:query        {:query "SELECT * FROM [dbo].[orders]"}
                                                   :output-table "out_t"}))))))

(deftest ^:parallel sql-server-expectation-with-leading-semicolon-materializes-test
  ;; Compiles text only; needs no SQL Server. The run swaps the tables of an expectation's SQL, then the driver
  ;; compiles that SQL into the `SELECT ... INTO` that materializes it.
  (let [replacements {{:schema "dbo" :table "orders"} {:db nil :schema nil :table "#mb_orders"}}
        materialize  (fn [sql]
                       (let [swapped (data-testing.compile/replace-tables :sqlserver sql replacements)]
                         (try
                           (driver/compile-create-temp-table :sqlserver {:table "#mb_expected"
                                                                         :query {:query swapped :params []}})
                           (catch Exception e
                             (ex-message e)))))
        cte          "WITH cte AS (SELECT id FROM dbo.orders) SELECT id FROM cte"]
    (testing "control: the CTE expectation without a leading semicolon is materialized"
      (is (= ["WITH cte AS (SELECT id AS id FROM [#mb_orders] AS orders) SELECT id INTO [#mb_expected] FROM cte" []]
             (materialize cte))))
    (testing "a leading semicolon, which SQL Server accepts, is materialized the same way"
      (is (= ["WITH cte AS (SELECT id AS id FROM [#mb_orders] AS orders) SELECT id INTO [#mb_expected] FROM cte" []]
             (materialize (str ";" cte)))))))

(deftest ^:parallel compile-transform-test
  (mt/test-driver :sqlserver
    (testing "compile-transform wraps each base table in a self-UNION subquery so the target doesn't inherit
              a source column's IDENTITY property, and injects a SELECT INTO"
      (testing "single table"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM products"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "ORDER BY is preserved on the outer query"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products ORDER BY date DESC" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM products ORDER BY date DESC"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "TOP + ORDER BY are both preserved on the outer query"
        (is (= ["SELECT TOP 10 * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products ORDER BY date DESC" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT TOP 10 * FROM products ORDER BY date DESC"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a schema-qualified table is wrapped, schema qualification preserved on the inner reference"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM dbo.products UNION ALL SELECT * FROM dbo.products WHERE 1 = 0) AS products" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM dbo.products"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a two-table join wraps both tables, each keeping its own alias"
        (is (= ["SELECT p.id, o.total INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS p JOIN (SELECT * FROM orders UNION ALL SELECT * FROM orders WHERE 1 = 0) AS o ON p.id = o.product_id" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT p.id, o.total FROM products p JOIN orders o ON p.id = o.product_id"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a self-join wraps the same table twice, each occurrence keeping its own distinct alias"
        (is (= ["SELECT a.id, b.id INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS a JOIN (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS b ON a.parent_id = b.id" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT a.id, b.id FROM products a JOIN products b ON a.parent_id = b.id"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a CTE is left untouched; the base table it references is wrapped"
        (is (= ["WITH cte AS (SELECT * FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products) SELECT * INTO [PRODUCTS_COPY] FROM cte" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "WITH cte AS (SELECT * FROM products) SELECT * FROM cte"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "an OR-ed WHERE passes through unchanged on the outer query"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products WHERE a = 1 OR b = 2" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM products WHERE a = 1 OR b = 2"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a derived table (subquery in FROM) is left untouched; the base table inside it is wrapped"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products) AS x" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM (SELECT * FROM products) x"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a table-valued function is left untouched"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM dbo.SOME_FUNC(1, 2) AS f" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM dbo.some_func(1, 2) AS f"}
                 :output-table "PRODUCTS_COPY"}))))
      (testing "a subquery in WHERE also has its base table wrapped"
        (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products WHERE id IN (SELECT product_id FROM (SELECT * FROM orders UNION ALL SELECT * FROM orders WHERE 1 = 0) AS orders)" nil]
               (driver/compile-transform
                :sqlserver
                {:query        {:query "SELECT * FROM products WHERE id IN (SELECT product_id FROM orders)"}
                 :output-table "PRODUCTS_COPY"})))))
    (testing "positional params appear exactly once (only bare table references are wrapped, not filters)"
      (is (= ["SELECT * INTO [PRODUCTS_COPY] FROM (SELECT * FROM products UNION ALL SELECT * FROM products WHERE 1 = 0) AS products WHERE id = ?" [42]]
             (driver/compile-transform
              :sqlserver
              {:query        {:query "SELECT * FROM products WHERE id = ?" :params [42]}
               :output-table "PRODUCTS_COPY"}))))
    (testing "a schema-qualified column reference is rewritten to the derived-table alias"
      (is (= ["SELECT products.id INTO [PRODUCTS_COPY] FROM (SELECT * FROM dbo.products UNION ALL SELECT * FROM dbo.products WHERE 1 = 0) AS products" nil]
             (driver/compile-transform
              :sqlserver
              {:query        {:query "SELECT dbo.products.id FROM dbo.products"}
               :output-table "PRODUCTS_COPY"}))))
    (testing "a catalog-qualified column reference is rewritten to the derived-table alias"
      (is (= ["SELECT products.id INTO [PRODUCTS_COPY] FROM (SELECT * FROM mydb.dbo.products UNION ALL SELECT * FROM mydb.dbo.products WHERE 1 = 0) AS products" nil]
             (driver/compile-transform
              :sqlserver
              {:query        {:query "SELECT mydb.dbo.products.id FROM mydb.dbo.products"}
               :output-table "PRODUCTS_COPY"}))))
    (testing "compile-insert generates INSERT INTO"
      (is (= ["INSERT INTO [PRODUCTS_COPY] SELECT * FROM products" nil]
             (driver/compile-insert
              :sqlserver
              {:query        {:query "SELECT * FROM products"}
               :output-table "PRODUCTS_COPY"}))))))

(deftest ^:parallel table-privileges-test
  (mt/test-driver :sqlserver
    (testing "`current-user-table-privileges` returns correct structure and privileges"
      (sql-jdbc.execute/do-with-connection-with-options
       :sqlserver (mt/id) nil
       (fn [conn]
         (let [privileges (sql-jdbc.sync/current-user-table-privileges :sqlserver {:connection conn})]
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
             (let [dbo-orders (filter (fn [priv]
                                        (and (= "dbo" (:schema priv))
                                             (= "ORDERS" (u/upper-case-en (:table priv)))))
                                      privileges)]
               (when (seq dbo-orders)
                 (is (every? :select dbo-orders)))))))))))

(deftest ^:parallel set-role-statement-escape-quotes-test
  (mt/test-driver :sqlserver
    (is (= "REVERT; EXECUTE AS USER = 'role''; SELECT sleep(10); --';"
           (sql-jdbc.execute/do-with-connection-with-options
            :sqlserver (mt/id) nil
            (fn [conn]
              (driver.sql-jdbc/set-role-statement :sqlserver conn "role'; SELECT sleep(10); --")))))))

(mt/defdataset ^:private datetime-offset
  [["datetime-offset"
    [{:field-name "start", :base-type {:native "DATETIMEOFFSET"}}
     {:field-name "end", :base-type {:native "DATETIMEOFFSET"}}]
    [["2025-10-10 09:00:00 +02:00" "2025-10-10 10:00:00 +02:00"]
     ["2025-10-11 09:15:00 +02:00" "2025-10-11 09:30:00 +02:00"]]]])

(deftest ^:parallel datetime-diff-with-datetime-offset-test
  (mt/test-driver :sqlserver
    (mt/dataset datetime-offset
      (let [mp (mt/metadata-provider)
            datetime-table (lib.metadata/table mp (mt/id :datetime-offset))
            start-col (lib.metadata/field mp (mt/id :datetime-offset :start))
            end-col (lib.metadata/field mp (mt/id :datetime-offset :end))
            diff-minutes (lib/expression-clause :datetime-diff
                                                [start-col end-col :minute]
                                                nil)]
        (is (= [[1 "2025-10-10T07:00:00Z" "2025-10-10T08:00:00Z" 60]
                [2 "2025-10-11T07:15:00Z" "2025-10-11T07:30:00Z" 15]]
               (-> (lib/query mp datetime-table)
                   (lib/expression "diff-minutes" diff-minutes)
                   (qp/process-query)
                   (mt/rows))))))))

(deftest ^:parallel compile-create-index-test
  (testing "nonclustered renders with double-quoted identifiers; UNIQUE only when asked, ASC/DESC per column"
    (is (= [["CREATE NONCLUSTERED INDEX \"by_cat\" ON \"t\" (\"category\")"]]
           (driver/compile-create-index :sqlserver nil "t"
                                        {:kind :nonclustered :name "by_cat" :columns [{:name "category"}]})))
    (is (= [["CREATE UNIQUE NONCLUSTERED INDEX \"by_cat\" ON \"dbo\".\"t\" (\"category\" DESC, \"price\" ASC)"]]
           (driver/compile-create-index :sqlserver "dbo" "t"
                                        {:kind :nonclustered :name "by_cat" :unique true
                                         :columns [{:name "category" :direction :desc} {:name "price" :direction :asc}]}))))
  (testing "clustered renders the CLUSTERED keyword"
    (is (= [["CREATE CLUSTERED INDEX \"by_cat\" ON \"t\" (\"category\")"]]
           (driver/compile-create-index :sqlserver nil "t"
                                        {:kind :clustered :name "by_cat" :columns [{:name "category"}]}))))
  (testing "SQL Server has no CREATE INDEX IF NOT EXISTS, so :if-not-exists guards via a T-SQL IF NOT EXISTS block"
    (let [[[stmt]] (driver/compile-create-index :sqlserver "dbo" "t"
                                                {:kind :nonclustered :name "by_cat" :if-not-exists true
                                                 :columns [{:name "category"}]})]
      (is (str/starts-with? stmt "IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = N'by_cat'")
          "guards on the index name before creating")
      (is (str/includes? stmt "CREATE NONCLUSTERED INDEX \"by_cat\"")
          "still emits the create")))
  (testing "a SQL-injection payload is escaped in every context the name lands: quoted identifier and N'' literal"
    (let [[[stmt]] (driver/compile-create-index :sqlserver "dbo" "t"
                                                {:kind :nonclustered :name "by\"cat'; DROP TABLE x; --" :if-not-exists true
                                                 :columns [{:name "cat\"; DROP TABLE x; --"}]})]
      (is (str/includes? stmt "CREATE NONCLUSTERED INDEX \"by\"\"cat'; DROP TABLE x; --\"")
          "index name is a doubled-quote identifier in the CREATE")
      (is (str/includes? stmt "(\"cat\"\"; DROP TABLE x; --\")")
          "column is a doubled-quote identifier")
      (is (str/includes? stmt "name = N'by\"cat''; DROP TABLE x; --'")
          "name in the IF NOT EXISTS guard is a doubled-quote N'' string literal"))))

(deftest ^:parallel connection-parameter-hosts-test
  (testing "`serverName` in additional-options overrides the host in the URL, so it counts as a connection host"
    (let [details {:host "real.example.com" :port 1433 :db "db"}
          hosts   #(set (driver/connection-parameter-hosts :sqlserver %))]
      (is (contains? (hosts (assoc details :additional-options "serverName=10.0.0.1")) "10.0.0.1"))
      (is (not (contains? (hosts details) "10.0.0.1"))))))

(deftest ^:parallel cancelation-poisons-connection-test
  (testing "discarding the Connection a query canceled on leaves the pool able to serve later queries (#39018)"
    (mt/test-driver :sqlserver
      (is (true? (sql-jdbc.execute/cancelation-poisons-connection? :sqlserver))
          "SQL Server does not recover from a cancelation on its own, so the Connection must not be recycled")
      (letfn [(rows [table n]
                (let [mp (mt/metadata-provider)]
                  (cond-> (lib/query mp (lib.metadata/table mp (mt/id table)))
                    n    (lib/limit n)
                    true (-> qp/process-query mt/rows))))]
        ;; stopping at the limit leaves the statement producing, which is what triggers the cancel-and-discard
        (is (= 4 (count (rows :venues 4))))
        (testing "and a later query reading every row still succeeds"
          (is (= 1000 (count (rows :checkins nil)))))))))

(defn- temp-table-rows [conn table]
  (driver/query-on-connection :sqlserver conn [(str "SELECT * FROM " table) []] {:max-rows 10}))

(defn- create-temp-table! [conn table sql params]
  (driver/execute-on-connection! :sqlserver conn
                                 (driver/compile-create-temp-table :sqlserver {:table table
                                                                               :query {:query sql :params params}})))

(deftest transform-testing-temp-tables-are-session-local-test
  (mt/test-driver :sqlserver
    (testing "a transform test's temp table is visible to its own session only"
      (let [table (driver/temp-table-name :sqlserver)]
        (driver/do-with-test-connection
         :sqlserver (lib.metadata/database (mt/metadata-provider))
         (fn [conn]
           (create-temp-table! conn table "SELECT 1 AS id" [])
           (is (= [[1]] (:rows (temp-table-rows conn table))))
           (driver/do-with-test-connection
            :sqlserver (lib.metadata/database (mt/metadata-provider))
            (fn [other-conn]
              (is (thrown-with-msg? Exception #"Invalid object name"
                                    (temp-table-rows other-conn table)))))))))))

(deftest transform-testing-temp-table-from-parameterized-query-test
  (mt/test-driver :sqlserver
    (testing "a temp table created by a query with bound parameters outlives the statement that created it"
      (let [table (driver/temp-table-name :sqlserver)]
        (driver/do-with-test-connection
         :sqlserver (lib.metadata/database (mt/metadata-provider))
         (fn [conn]
           (create-temp-table! conn table "SELECT CAST(? AS nvarchar(50)) AS name, CAST(? AS decimal(10,2)) AS price"
                               ["abc" 1.5M])
           (is (=? {:rows [["abc" 1.50M]]} (temp-table-rows conn table)))))))
    (testing "the test connection runs temp table statements as batches, and gets its prepare method back afterwards"
      (let [physical (atom nil)]
        (driver/do-with-test-connection
         :sqlserver (lib.metadata/database (mt/metadata-provider))
         (fn [^java.sql.Connection conn]
           (let [sqlserver-conn (.unwrap conn com.microsoft.sqlserver.jdbc.ISQLServerConnection)]
             (reset! physical sqlserver-conn)
             (is (= "scopeTempTablesToConnection"
                    (.getPrepareMethod ^com.microsoft.sqlserver.jdbc.ISQLServerConnection sqlserver-conn))))))
        (is (= "prepexec" (.getPrepareMethod ^com.microsoft.sqlserver.jdbc.ISQLServerConnection @physical)))))))

(deftest ^:parallel discrete-percentile-test
  (let [price               (meta/field-metadata :venues :price)
        compile-aggregation (fn [major-version price-database-type aggregation]
                              (sql.qp-test-util/compile-venues-aggregation
                               {:engine :sqlserver, :dbms-version {:semantic-version [major-version 0]}}
                               [{:id (meta/id :venues :price), :database-type price-database-type}]
                               aggregation))
        discrete            #(lib/update-options % assoc :percentile-type :discrete)]
    (testing "SQL Server 2022 (major version 16) and newer"
      (sql.qp-test-util/test-percentile-sql
       {:engine :sqlserver, :dbms-version {:semantic-version [16 0]}}
       [{:id (meta/id :venues :price), :database-type "int"}]
       (update-vals sql.qp-test-util/standard-percentile-sql #(str "APPROX_" %))))
    (testing "APPROX_PERCENTILE_DISC cannot order by a decimal or numeric value, so those are cast to float"
      (are [database-type] (str/includes?
                            (compile-aggregation 16 database-type (discrete (lib/median price)))
                            "APPROX_PERCENTILE_DISC(0.5) within group (order by CAST(\"PUBLIC\".\"VENUES\".\"PRICE\" AS float))")
        "decimal"
        "numeric"
        "numeric identity")
      (testing "and so is an expression, whose type is not known"
        (is (str/includes?
             (compile-aggregation 16 "int" (discrete (lib/median (lib/* price 1.5))))
             "APPROX_PERCENTILE_DISC(0.5) within group (order by CAST(\"PUBLIC\".\"VENUES\".\"PRICE\" * 1.5 AS float))")))
      (testing "APPROX_PERCENTILE_CONT takes a decimal as it is"
        (is (str/includes?
             (compile-aggregation 16 "decimal" (lib/median price))
             "APPROX_PERCENTILE_CONT(0.5) within group (order by \"PUBLIC\".\"VENUES\".\"PRICE\")"))))
    (testing "older versions have no APPROX_PERCENTILE_DISC, so the QP rejects discrete percentiles"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not supported by sqlserver driver"
                            (compile-aggregation 15 "int" (discrete (lib/median price))))))))

(mt/defdataset ^:private decimal-prices
  [["prices"
    [{:field-name "price", :base-type {:native "DECIMAL(10, 2)"}}]
    [[1.10M] [2.20M] [3.30M] [10.99M]]]])

(deftest discrete-percentile-of-decimal-column-test
  (testing "a discrete percentile of a DECIMAL column runs, and returns a value of the column"
    (mt/test-driver :sqlserver
      (when (driver.u/supports? :sqlserver :percentile-aggregations/discrete (mt/db))
        (mt/dataset decimal-prices
          (let [mp        (mt/metadata-provider)
                price     (lib.metadata/field mp (mt/id :prices :price))
                aggregate (fn [aggregation]
                            (-> (lib/query mp (lib.metadata/table mp (mt/id :prices)))
                                (lib/aggregate (lib/update-options aggregation assoc :percentile-type :discrete))
                                qp/process-query
                                mt/rows
                                ffirst
                                double))]
            (is (= "decimal" (u/lower-case-en (:database-type price))))
            (is (= 2.2 (aggregate (lib/median price))))
            (is (= 3.3 (aggregate (lib/percentile price 0.75))))))))))

(defn- run-teardown-statements!
  "Runs teardown for workspace user `ws_user` and schema `ws_schema` on a stub connection. `failures` maps a substring
  to an error: the stub throws that error for each statement that contains the substring. Returns each SQL statement
  teardown ran, in order, the error it threw, and whether it discarded the connection."
  [failures]
  (let [statements (atom [])
        discarded? (atom false)
        stmt       (reify java.sql.Statement
                     (^boolean execute [_ ^String sql]
                       (swap! statements conj sql)
                       (doseq [[fail-on ^Throwable error] failures]
                         (when (str/includes? sql fail-on)
                           (throw error)))
                       false)
                     (close [_]))
        conn       (reify java.sql.Connection
                     (createStatement [_] stmt))]
    (try
      (with-redefs [driver.u/ensure-lib-database                         identity
                    sql-jdbc.execute/do-with-connection-with-options (fn [_driver _db _opts f] (f conn))
                    sql-jdbc.conn/discard-pooled-connection!          (fn [c] (when (identical? c conn) (reset! discarded? true)))]
        (driver/destroy-workspace-isolation! :sqlserver {} {:schema           "ws_schema"
                                                            :database_details {:user "ws_user"}}))
      {:statements @statements, :discarded? @discarded?}
      (catch Throwable t
        {:statements @statements, :discarded? @discarded?, :error t}))))

(defn- statement-kinds
  "The kind of each teardown statement in `statements`, such as `DROP SCHEMA` or `SET LOCK_TIMEOUT -1`."
  [statements]
  (map #(re-find #"SET LOCK_TIMEOUT -?\d+|ALTER LOGIN|KILL|DROP TABLE|DROP SCHEMA|DROP USER|DROP LOGIN" %) statements))

(def ^:private all-teardown-statement-kinds
  ["SET LOCK_TIMEOUT 30000" "ALTER LOGIN" "KILL" "DROP TABLE" "DROP SCHEMA" "DROP USER" "DROP LOGIN" "SET LOCK_TIMEOUT -1"])

(defn- sql-error [code]
  (java.sql.SQLException. (str "error " code) "S0001" (int code)))

(deftest destroy-workspace-isolation-quotes-table-names-test
  (testing "Teardown builds each DROP TABLE with QUOTENAME on the schema name and the table name. This checks the SQL text only; it does not run it on SQL Server."
    (is (= [;; a bound on how long each statement below waits for a lock
            "SET LOCK_TIMEOUT 30000"
            ;; disable the login and end its sessions before any drop, so none of them holds a lock the drops wait on
            "IF EXISTS (SELECT * FROM master.sys.server_principals WHERE name = 'ws_user') ALTER LOGIN \"ws_user\" DISABLE"
            (str "DECLARE @kill_sessions_sql NVARCHAR(MAX) = ''; "
                 "SELECT @kill_sessions_sql += 'KILL ' + CAST(session_id AS VARCHAR(10)) + '; ' "
                 "FROM sys.dm_exec_sessions WHERE login_name = 'ws_user'; "
                 "EXEC sp_executesql @kill_sessions_sql")
            (str "DECLARE @drop_tables_sql NVARCHAR(MAX) = ''; "
                 "SELECT @drop_tables_sql += 'DROP TABLE ' + QUOTENAME(SCHEMA_NAME(schema_id)) + '.' + QUOTENAME(name) + '; ' "
                 "FROM sys.tables WHERE schema_id = SCHEMA_ID('ws_schema'); "
                 "EXEC sp_executesql @drop_tables_sql")
            "IF EXISTS (SELECT * FROM sys.schemas WHERE name = 'ws_schema') DROP SCHEMA \"ws_schema\""
            "IF EXISTS (SELECT * FROM sys.database_principals WHERE name = 'ws_user') DROP USER \"ws_user\""
            "IF EXISTS (SELECT * FROM master.sys.server_principals WHERE name = 'ws_user') DROP LOGIN \"ws_user\""
            ;; the connection goes back to the pool with the default, which waits for a lock without a bound
            "SET LOCK_TIMEOUT -1"]
           (:statements (run-teardown-statements! {}))))))

(deftest destroy-workspace-isolation-lock-timeout-test
  (testing "a DROP TABLE that times out waiting for a lock answers a 409 the caller can retry, skips DROP SCHEMA, still drops the user and the login, and restores the lock timeout"
    (let [{:keys [statements error]} (run-teardown-statements! {"DROP TABLE" (java.sql.SQLException. "Lock request time out period exceeded." "S00051" 1222)})]
      (is (=? {:status-code 409} (ex-data error)))
      (is (str/starts-with? (ex-message error) "Another session holds a lock that removing this workspace needs"))
      (is (= 1222 (.getErrorCode ^java.sql.SQLException (ex-cause error))))
      (is (= ["SET LOCK_TIMEOUT 30000" "ALTER LOGIN" "KILL" "DROP TABLE" "DROP USER" "DROP LOGIN" "SET LOCK_TIMEOUT -1"]
             (statement-kinds statements)))))
  (testing "a lock timeout at DROP SCHEMA answers a 409, and the user and the login are still dropped"
    (let [{:keys [statements error]} (run-teardown-statements! {"DROP SCHEMA" (sql-error 1222)})]
      (is (=? {:status-code 409} (ex-data error)))
      (is (= all-teardown-statement-kinds (statement-kinds statements)))))
  (testing "another error is thrown as it is, and the lock timeout is restored"
    (let [{:keys [statements error]} (run-teardown-statements! {"DROP LOGIN" (sql-error 15434)})]
      (is (= 15434 (.getErrorCode ^java.sql.SQLException error)))
      (is (= "SET LOCK_TIMEOUT -1" (last statements))))))

(deftest destroy-workspace-isolation-runs-every-drop-test
  (testing "a DROP SCHEMA that fails, as it does on a schema that holds a sequence (3729), still drops the user and the login, and throws its error"
    (let [{:keys [statements error discarded?]} (run-teardown-statements! {"DROP SCHEMA" (sql-error 3729)})]
      (is (= 3729 (.getErrorCode ^java.sql.SQLException error)))
      (is (= all-teardown-statement-kinds (statement-kinds statements)))
      (is (false? discarded?))))
  (testing "a KILL that fails, as it does when a session ends first (6106), still runs every drop"
    (let [{:keys [statements error]} (run-teardown-statements! {"KILL" (sql-error 6106)})]
      (is (= 6106 (.getErrorCode ^java.sql.SQLException error)))
      (is (= all-teardown-statement-kinds (statement-kinds statements)))))
  (testing "a DROP TABLE that fails, as it does on a table another workspace table references (3726), skips DROP SCHEMA, which cannot succeed while a table is left, and still drops the user and the login"
    (let [{:keys [statements error]} (run-teardown-statements! {"DROP TABLE" (sql-error 3726)})]
      (is (= 3726 (.getErrorCode ^java.sql.SQLException error)))
      (is (= ["SET LOCK_TIMEOUT 30000" "ALTER LOGIN" "KILL" "DROP TABLE" "DROP USER" "DROP LOGIN" "SET LOCK_TIMEOUT -1"]
             (statement-kinds statements)))))
  (testing "the first error is thrown, with each later error attached as suppressed"
    (let [{:keys [error]} (run-teardown-statements! {"DROP SCHEMA" (sql-error 3729), "DROP LOGIN" (sql-error 15434)})]
      (is (= 3729 (.getErrorCode ^java.sql.SQLException error)))
      (is (= [15434] (map #(.getErrorCode ^java.sql.SQLException %) (.getSuppressed ^Throwable error))))))
  (testing "a first error of 1222 is the 409, and a later error is attached to it as suppressed"
    (let [{:keys [error]} (run-teardown-statements! {"DROP TABLE" (sql-error 1222), "DROP LOGIN" (sql-error 15434)})]
      (is (=? {:status-code 409} (ex-data error)))
      (is (= [15434] (map #(.getErrorCode ^java.sql.SQLException %) (.getSuppressed ^Throwable error)))))))

(deftest destroy-workspace-isolation-lock-timeout-reset-fails-test
  (testing "a failed reset of the lock timeout is attached to the teardown error as suppressed, and the connection is discarded"
    (let [{:keys [statements error discarded?]} (run-teardown-statements! {"DROP SCHEMA"         (sql-error 3729)
                                                                           "SET LOCK_TIMEOUT -1" (sql-error 50000)})]
      (is (= 3729 (.getErrorCode ^java.sql.SQLException error)))
      (is (= [50000] (map #(.getErrorCode ^java.sql.SQLException %) (.getSuppressed ^Throwable error))))
      (is (= all-teardown-statement-kinds (statement-kinds statements)))
      (is (true? discarded?))))
  (testing "a failed reset after every statement succeeded is logged, not thrown, and the connection is discarded"
    (let [{:keys [error discarded?]} (run-teardown-statements! {"SET LOCK_TIMEOUT -1" (sql-error 50000)})]
      (is (nil? error))
      (is (true? discarded?))))
  (testing "a teardown that succeeds keeps the connection"
    (is (false? (:discarded? (run-teardown-statements! {}))))))

(deftest ^:parallel workspace-init-sqls-test
  (testing "init creates the login, user and schema outright: it neither adopts an existing one nor resets a login's password"
    (is (= ["CREATE LOGIN \"ws_user\" WITH PASSWORD = N'pa''ss'"
            "CREATE USER \"ws_user\" FOR LOGIN \"ws_user\""
            "EXEC('CREATE SCHEMA \"ws_schema\"')"
            "GRANT ALTER, SELECT, INSERT, UPDATE, DELETE ON SCHEMA::\"ws_schema\" TO \"ws_user\""
            "GRANT CREATE TABLE TO \"ws_user\""]
           (#'sqlserver/workspace-init-sqls "ws_user" "pa'ss" "ws_schema")))))

(defn- workspace-isolation-fixture
  "A fresh workspace map with isolation details for the test database, and the admin and workspace-user specs."
  []
  (let [database (mt/db)
        details  (:details database)
        run-id   (subs (str (random-uuid)) 0 8)
        ws       {:id (Long/parseLong run-id 16) :name (str "ws-sqlserver-" run-id)}
        ws       (merge ws (driver/workspace-isolation-details :sqlserver database ws))]
    {:database   database
     :ws         ws
     :admin-spec (sql-jdbc.conn/connection-details->spec :sqlserver details)
     :user-spec  (sql-jdbc.conn/connection-details->spec :sqlserver (merge details (:database_details ws)))}))

(defn- principal-counts [admin-spec ws]
  (first (jdbc/query admin-spec
                     [(str "SELECT (SELECT COUNT(*) FROM master.sys.server_principals WHERE name = ?) AS logins, "
                           "(SELECT COUNT(*) FROM sys.database_principals WHERE name = ?) AS users, "
                           "(SELECT COUNT(*) FROM sys.schemas WHERE name = ?) AS schemas")
                      (-> ws :database_details :user) (-> ws :database_details :user) (:schema ws)])))

(deftest ^:synchronized init-workspace-isolation-refuses-existing-objects-test
  (mt/test-driver :sqlserver
    (let [{:keys [database ws admin-spec]} (workspace-isolation-fixture)
          user (-> ws :database_details :user)]
      (testing "an existing login of the workspace user's name is refused before any DDL, and its password is kept"
        (try
          (jdbc/execute! admin-spec [(format "CREATE LOGIN [%s] WITH PASSWORD = N'Other!Passw0rd'" user)])
          (let [e (is (thrown? clojure.lang.ExceptionInfo (driver/init-workspace-isolation! :sqlserver database ws)))]
            (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data e)))
            (is (str/includes? (ex-message e) (str "login \"" user "\""))))
          (is (= {:logins 1, :users 0, :schemas 0} (principal-counts admin-spec ws)))
          ;; the login has no user in the test database, so it signs in to master
          (is (= [{:one 1}]
                 (jdbc/query (sql-jdbc.conn/connection-details->spec
                              :sqlserver (assoc (:details database) :user user :password "Other!Passw0rd" :db "master"))
                             ["SELECT 1 AS one"])))
          (finally
            (jdbc/execute! admin-spec [(format "DROP LOGIN [%s]" user)]))))
      (testing "an existing schema of the workspace's name is refused, and nothing is created"
        (try
          (jdbc/execute! admin-spec [(format "CREATE SCHEMA [%s]" (:schema ws))])
          (let [e (is (thrown? clojure.lang.ExceptionInfo (driver/init-workspace-isolation! :sqlserver database ws)))]
            (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data e))))
          (is (= {:logins 0, :users 0, :schemas 1} (principal-counts admin-spec ws)))
          (finally
            (jdbc/execute! admin-spec [(format "DROP SCHEMA [%s]" (:schema ws))]))))
      (testing "a login made after the existence check fails the init, which rolls back everything it made"
        (try
          (jdbc/execute! admin-spec [(format "CREATE LOGIN [%s] WITH PASSWORD = N'Other!Passw0rd'" user)])
          (mt/with-dynamic-fn-redefs [sqlserver/existing-workspace-principals (constantly [])]
            (let [e (is (thrown? clojure.lang.ExceptionInfo (driver/init-workspace-isolation! :sqlserver database ws)))]
              (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data e)))))
          (is (= {:logins 1, :users 0, :schemas 0} (principal-counts admin-spec ws)))
          (finally
            (jdbc/execute! admin-spec [(format "DROP LOGIN [%s]" user)]))))
      (testing "a schema made after the existence check fails the init after CREATE LOGIN and CREATE USER ran, and the rollback removes both"
        (try
          (jdbc/execute! admin-spec [(format "CREATE SCHEMA [%s]" (:schema ws))])
          (mt/with-dynamic-fn-redefs [sqlserver/existing-workspace-principals (constantly [])]
            (let [e (is (thrown? clojure.lang.ExceptionInfo (driver/init-workspace-isolation! :sqlserver database ws)))]
              (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data e)))))
          (is (= {:logins 0, :users 0, :schemas 1} (principal-counts admin-spec ws)))
          (finally
            (jdbc/execute! admin-spec [(format "DROP SCHEMA [%s]" (:schema ws))])))))))

(def ^:private admin-with-session-permissions
  "What [[sqlserver/admin-session-permissions]] returns for an admin login that can see and end any session."
  {:login "[admin]", :view-sessions? true, :end-sessions? true})

(deftest check-admin-can-end-sessions-test
  (let [check! #'sqlserver/check-admin-can-end-sessions!]
    (testing "a login with both permissions, such as a sysadmin, passes"
      (is (nil? (check! admin-with-session-permissions))))
    (testing "a login without VIEW SERVER STATE gets a 412 that names it and its GRANT"
      (let [e (is (thrown? clojure.lang.ExceptionInfo (check! (assoc admin-with-session-permissions :view-sessions? false))))]
        (is (= {:status-code 412, :workspace/cleanup? false} (ex-data e)))
        (is (= (str "The admin connection's login [admin] lacks VIEW SERVER STATE, which it needs to see and end the "
                    "workspace user's sessions when it removes the workspace. Have an administrator run "
                    "`USE master; GRANT VIEW SERVER STATE TO [admin];` and retry.")
               (ex-message e)))))
    (testing "a login without ALTER ANY CONNECTION gets a 412 that names it and its GRANT"
      (let [e (is (thrown? clojure.lang.ExceptionInfo (check! (assoc admin-with-session-permissions :end-sessions? false))))]
        (is (= {:status-code 412, :workspace/cleanup? false} (ex-data e)))
        (is (str/includes? (ex-message e) "lacks ALTER ANY CONNECTION,"))
        (is (str/includes? (ex-message e) "`USE master; GRANT ALTER ANY CONNECTION TO [admin];`"))))
    (testing "a login without either gets a 412 that names both"
      (let [e (is (thrown? clojure.lang.ExceptionInfo (check! {:login "[admin]", :view-sessions? false, :end-sessions? false})))]
        (is (str/includes? (ex-message e) "lacks VIEW SERVER STATE and ALTER ANY CONNECTION,"))
        (is (str/includes? (ex-message e)
                           "`USE master; GRANT VIEW SERVER STATE TO [admin]; GRANT ALTER ANY CONNECTION TO [admin];`"))))))

(defn- recording-connection
  "A Connection whose batch, rollback and commit throw `batch-error`, `rollback-error` and `commit-error` when each is
  non-nil. Each JDBC call it gets is appended to `calls` as `[method-name & args]`."
  ^java.sql.Connection [calls {:keys [^Throwable batch-error ^Throwable rollback-error ^Throwable commit-error]}]
  (letfn [(proxy-of [^Class iface handle]
            (java.lang.reflect.Proxy/newProxyInstance
             (.getClassLoader iface)
             (into-array Class [iface])
             (reify java.lang.reflect.InvocationHandler
               (invoke [_ _ method args]
                 (swap! calls conj (into [(.getName ^java.lang.reflect.Method method)] args))
                 (handle (.getName ^java.lang.reflect.Method method))))))]
    (proxy-of java.sql.Connection
              (fn [method]
                (case method
                  "createStatement" (proxy-of java.sql.Statement
                                              (fn [method]
                                                (when (and (= "executeBatch" method) batch-error)
                                                  (throw batch-error))))
                  "rollback"        (when rollback-error (throw rollback-error))
                  "commit"          (when commit-error (throw commit-error))
                  nil)))))

(deftest ^:synchronized init-workspace-isolation-checks-session-permissions-first-test
  (testing "init refuses an admin login that cannot end sessions before it looks for existing objects or runs any DDL"
    (let [calls (atom [])
          e     (is (thrown? clojure.lang.ExceptionInfo
                             (with-redefs [sqlserver/admin-session-permissions
                                           (constantly (assoc admin-with-session-permissions :end-sessions? false))
                                           sqlserver/existing-workspace-principals
                                           (fn [& _] (swap! calls conj ["existing-workspace-principals"]) [])
                                           sql-jdbc.execute/do-with-connection-with-options
                                           (fn [_driver _db _options f] (f (recording-connection calls {})))]
                               (driver/init-workspace-isolation! :sqlserver
                                                                 {:lib/type :metadata/database, :id 1, :engine :sqlserver}
                                                                 {:schema           "ws_schema"
                                                                  :database_details {:user "ws_user", :password "s3cret"}}))))]
      (is (= {:status-code 412, :workspace/cleanup? false} (ex-data e)))
      (is (= [] @calls)))))

(deftest ^:synchronized init-workspace-isolation-rollback-failure-test
  (let [ws       {:schema "ws_schema", :database_details {:user "ws_user", :password "s3cret"}}
        database {:lib/type :metadata/database, :id 1, :engine :sqlserver}
        init!    (fn [calls rollback-error]
                   (with-redefs [sqlserver/admin-session-permissions   (constantly admin-with-session-permissions)
                                 sqlserver/existing-workspace-principals (constantly [])
                                 ;; the real one ignores non-c3p0 connections, so record the call instead
                                 sql-jdbc.conn/discard-pooled-connection! (fn [_conn] (swap! calls conj ["discard"]))
                                 sql-jdbc.execute/do-with-connection-with-options
                                 (fn [_driver _db _options f]
                                   (f (recording-connection calls
                                                            {:batch-error    (java.sql.SQLException. "batch failed" "S0001" 15025)
                                                             :rollback-error rollback-error})))]
                     (driver/init-workspace-isolation! :sqlserver database ws)))]
    (testing "after a successful rollback, autocommit is restored"
      (let [calls (atom [])]
        (is (thrown? clojure.lang.ExceptionInfo (init! calls nil)))
        (is (= [["rollback"] ["setAutoCommit" true]]
               (filterv (comp #{"rollback" "setAutoCommit" "commit" "discard"} first) (drop 1 @calls))))))
    (testing "after a failed rollback, autocommit stays off (turning it on commits the partial batch), the connection is discarded and the original error is kept"
      (let [calls (atom [])
            e     (is (thrown? clojure.lang.ExceptionInfo (init! calls (java.sql.SQLException. "connection reset"))))]
        (is (=? {:status-code 409, :workspace/cleanup? false} (ex-data e)))
        (is (str/includes? (ex-message e) "batch failed"))
        (testing "the rollback error is attached to the thrown error's cause chain as suppressed"
          (is (some #(= "connection reset" (ex-message %))
                    (mapcat #(.getSuppressed ^Throwable %) (take-while some? (iterate ex-cause e))))))
        (is (= [["rollback"] ["discard"]]
               (filterv (comp #{"rollback" "setAutoCommit" "commit" "discard"} first) (drop 1 @calls))))))))

(deftest ^:synchronized init-workspace-isolation-marks-errors-before-commit-test
  (let [ws       {:schema "ws_schema", :database_details {:user "ws_user", :password "s3cret"}}
        database {:lib/type :metadata/database, :id 1, :engine :sqlserver}
        init!    (fn [existing-principals errors]
                   (with-redefs [sqlserver/admin-session-permissions   (constantly admin-with-session-permissions)
                                 sqlserver/existing-workspace-principals existing-principals
                                 sql-jdbc.execute/do-with-connection-with-options
                                 (fn [_driver _db _options f]
                                   (f (recording-connection (atom []) errors)))]
                     (driver/init-workspace-isolation! :sqlserver database ws)))]
    (testing "an error from the existence check, before any DDL, says that there is nothing to tear down"
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (init! (fn [& _] (throw (java.sql.SQLException. "Connection reset" "08S01" 0))) {})))]
        (is (=? {:workspace/cleanup? false} (ex-data e)))
        (is (= "Connection reset" (ex-message e)))))
    (testing "an init DDL statement that fails rolls the transaction back, so there is nothing to tear down"
      (let [e (is (thrown? clojure.lang.ExceptionInfo
                           (init! (constantly [])
                                  {:batch-error (java.sql.SQLException. "permission denied" "S0001" 15247)})))]
        (is (=? {:workspace/cleanup? false} (ex-data e)))
        (is (str/includes? (ex-message e) "permission denied"))))
    (testing "a failed COMMIT may have committed, so the error does not say there is nothing to tear down"
      (let [e (is (thrown? Exception
                           (init! (constantly [])
                                  {:commit-error (java.sql.SQLException. "Connection reset" "08S01" 0)})))]
        (is (not (contains? (ex-data e) :workspace/cleanup?)))
        (is (= "Connection reset" (ex-message e)))))))

(deftest ^:synchronized provision-after-a-failed-existence-check-keeps-same-named-objects-test
  (mt/test-driver :sqlserver
    (testing "when init's existence check fails, provisioning does not tear down, so another workspace's login, schema and table survive"
      (mt/with-temp [:model/Workspace {ws-id :id} {:name "sqlserver-existence-check" :creator_id (mt/user->id :crowberto)}
                     :model/WorkspaceDatabase {wsd-id :id} {:workspace_id     ws-id
                                                            :database_id      (mt/id)
                                                            :input_schemas    ["dbo"]
                                                            :database_details {}
                                                            :status           :provisioning}]
        (let [database    (mt/db)
              admin-spec  (sql-jdbc.conn/connection-details->spec :sqlserver (:details database))
              ws          (ws.provisioning/details ws.provisioning/dispatching-provisioner :sqlserver database
                                                   {:id wsd-id :name (str "wsd-" wsd-id)})
              user        (-> ws :database_details :user)
              schema      (:schema ws)
              destroyed   (atom 0)
              provisioner (reify ws.provisioning/Provisioner
                            (details [_ driver db workspace]
                              (ws.provisioning/details ws.provisioning/dispatching-provisioner driver db workspace))
                            (init! [_ driver db workspace]
                              (ws.provisioning/init! ws.provisioning/dispatching-provisioner driver db workspace))
                            (grant! [_ driver db workspace schemas]
                              (ws.provisioning/grant! ws.provisioning/dispatching-provisioner driver db workspace schemas))
                            (revoke! [_ _ _ _ _] nil)
                            (destroy! [_ driver db workspace]
                              (swap! destroyed inc)
                              (ws.provisioning/destroy! ws.provisioning/dispatching-provisioner driver db workspace)))]
          (try
            (jdbc/execute! admin-spec [(format "CREATE LOGIN [%s] WITH PASSWORD = N'Other!Passw0rd'" user)])
            (jdbc/execute! admin-spec [(format "CREATE SCHEMA [%s]" schema)])
            (jdbc/execute! admin-spec [(format "CREATE TABLE [%s].[kept] (id INT)" schema)])
            (mt/with-dynamic-fn-redefs [sqlserver/existing-workspace-principals
                                        (fn [& _] (throw (java.sql.SQLException. "Connection reset" "08S01" 0)))]
              (let [e (is (thrown? clojure.lang.ExceptionInfo
                                   (ws.provisioning/provision-workspace-database! wsd-id provisioner)))]
                (is (=? {:workspace/cleanup? false} (ex-data e)))))
            (is (zero? @destroyed))
            (is (= {:logins 1, :users 0, :schemas 1} (principal-counts admin-spec ws)))
            (is (= [{:n 1}]
                   (jdbc/query admin-spec ["SELECT COUNT(*) AS n FROM sys.tables WHERE schema_id = SCHEMA_ID(?) AND name = 'kept'"
                                           schema])))
            (finally
              (jdbc/execute! admin-spec [(format "IF OBJECT_ID(N'[%s].[kept]') IS NOT NULL DROP TABLE [%s].[kept]" schema schema)])
              (jdbc/execute! admin-spec [(format "IF SCHEMA_ID(N'%s') IS NOT NULL DROP SCHEMA [%s]" schema schema)])
              (jdbc/execute! admin-spec [(format "IF SUSER_ID(N'%s') IS NOT NULL DROP LOGIN [%s]" user user)]))))))))

(deftest ^:synchronized init-workspace-isolation-refuses-admin-without-session-permissions-test
  (mt/test-driver :sqlserver
    (testing "an admin login without VIEW SERVER STATE and ALTER ANY CONNECTION gets a 412, and init creates nothing"
      (let [{:keys [database ws admin-spec]} (workspace-isolation-fixture)
            admin       (str "wsfix_admin_" (subs (str (random-uuid)) 0 8))
            password    "Admin!Passw0rd"
            master-spec (sql-jdbc.conn/connection-details->spec :sqlserver (assoc (:details database) :db "master"))]
        (try
          (jdbc/execute! admin-spec [(format "CREATE LOGIN [%s] WITH PASSWORD = N'%s'" admin password)])
          (jdbc/execute! admin-spec [(format "CREATE USER [%s] FOR LOGIN [%s]" admin admin)])
          ;; enough to create the workspace's objects, so only the session permissions are missing
          (jdbc/execute! master-spec [(format "GRANT ALTER ANY LOGIN TO [%s]" admin)])
          (jdbc/execute! admin-spec [(format "ALTER ROLE db_owner ADD MEMBER [%s]" admin)])
          (mt/with-temp [:model/Database low-db {:engine  :sqlserver
                                                 :details (assoc (:details database) :user admin :password password)}]
            (try
              (let [e (is (thrown? clojure.lang.ExceptionInfo (driver/init-workspace-isolation! :sqlserver low-db ws)))]
                (is (=? {:status-code 412, :workspace/cleanup? false} (ex-data e)))
                (is (str/includes? (ex-message e) "lacks VIEW SERVER STATE and ALTER ANY CONNECTION,")))
              (is (= {:logins 0, :users 0, :schemas 0} (principal-counts admin-spec ws)))
              (testing "with VIEW SERVER STATE granted, the 412 names only ALTER ANY CONNECTION"
                (jdbc/execute! master-spec [(format "GRANT VIEW SERVER STATE TO [%s]" admin)])
                (let [e (is (thrown? clojure.lang.ExceptionInfo (driver/init-workspace-isolation! :sqlserver low-db ws)))]
                  (is (=? {:status-code 412} (ex-data e)))
                  (is (str/includes? (ex-message e) "lacks ALTER ANY CONNECTION,"))
                  (is (str/includes? (ex-message e) (format "`USE master; GRANT ALTER ANY CONNECTION TO [%s];`" admin))))
                (is (= {:logins 0, :users 0, :schemas 0} (principal-counts admin-spec ws))))
              (finally
                (sql-jdbc.conn/invalidate-pool-for-db! (:id low-db)))))
          (finally
            (jdbc/execute! admin-spec [(format (str "DECLARE @kill NVARCHAR(MAX) = ''; "
                                                    "SELECT @kill += 'BEGIN TRY KILL ' + CAST(session_id AS VARCHAR(10)) + '; END TRY BEGIN CATCH IF ERROR_NUMBER() <> 6106 THROW; END CATCH; ' "
                                                    "FROM sys.dm_exec_sessions WHERE login_name = '%s'; "
                                                    "EXEC sp_executesql @kill")
                                               admin)]
                           {:transaction? false})
            (jdbc/execute! admin-spec [(format "IF USER_ID(N'%s') IS NOT NULL DROP USER [%s]" admin admin)])
            (jdbc/execute! admin-spec [(format "IF SUSER_ID(N'%s') IS NOT NULL DROP LOGIN [%s]" admin admin)])))))))

(deftest ^:synchronized destroy-workspace-isolation-lock-timeout-live-test
  (mt/test-driver :sqlserver
    (testing "teardown answers a 409 within the lock timeout while another login's session holds a lock on a workspace table, and finishes once it ends"
      (let [{:keys [database ws admin-spec user-spec]} (workspace-isolation-fixture)
            table (format "[%s].[locked]" (:schema ws))]
        (try
          (driver/init-workspace-isolation! :sqlserver database ws)
          (jdbc/execute! user-spec [(str "CREATE TABLE " table " (id INT)")])
          (jdbc/with-db-transaction [holder admin-spec]
            ;; the admin login's insert holds its lock until the transaction ends, and teardown kills only the
            ;; workspace user's sessions
            (jdbc/execute! holder [(str "INSERT INTO " table " VALUES (1)")])
            (let [started   (System/nanoTime)
                  destroyed (future (try (driver/destroy-workspace-isolation! :sqlserver database ws)
                                         :done
                                         (catch Throwable t t)))
                  result    (deref destroyed 60000 :timed-out)
                  seconds   (/ (- (System/nanoTime) started) 1e9)]
              (is (instance? clojure.lang.ExceptionInfo result))
              (is (=? {:status-code 409} (ex-data result)))
              (is (< 29 seconds 45))
              (is (= {:logins 0, :users 0, :schemas 1} (principal-counts admin-spec ws))
                  "the drops of the user and the login do not wait on the table's lock")))
          (driver/destroy-workspace-isolation! :sqlserver database ws)
          (is (= {:logins 0, :users 0, :schemas 0} (principal-counts admin-spec ws)))
          (finally
            (driver/destroy-workspace-isolation! :sqlserver database ws)))))))

(deftest ^:synchronized destroy-workspace-isolation-drops-login-when-schema-stays-test
  (mt/test-driver :sqlserver
    (testing "teardown drops the user and the login when DROP SCHEMA fails on an object teardown does not drop, such as a sequence"
      (let [{:keys [database ws admin-spec user-spec]} (workspace-isolation-fixture)
            sequence (format "[%s].[ws_seq]" (:schema ws))]
        (try
          (driver/init-workspace-isolation! :sqlserver database ws)
          ;; ALTER on the schema lets the workspace user create a sequence in it
          (jdbc/execute! user-spec [(str "CREATE SEQUENCE " sequence)])
          (let [e (is (thrown? java.sql.SQLException (driver/destroy-workspace-isolation! :sqlserver database ws)))]
            ;; 3729: cannot drop schema because it is being referenced by object
            (is (= 3729 (.getErrorCode ^java.sql.SQLException e))))
          (is (= {:logins 0, :users 0, :schemas 1} (principal-counts admin-spec ws)))
          (is (= [{:sequences 1}]
                 (jdbc/query admin-spec ["SELECT COUNT(*) AS sequences FROM sys.sequences WHERE schema_id = SCHEMA_ID(?)"
                                         (:schema ws)])))
          (finally
            (jdbc/execute! admin-spec [(str "DROP SEQUENCE IF EXISTS " sequence)])
            (driver/destroy-workspace-isolation! :sqlserver database ws)))))))

(deftest ^:synchronized destroy-workspace-isolation-ends-sessions-first-test
  (mt/test-driver :sqlserver
    (testing "teardown completes while a session of the workspace user holds a lock on one of its tables"
      (let [{:keys [database ws admin-spec user-spec]} (workspace-isolation-fixture)
            table (format "[%s].[locked]" (:schema ws))]
        (try
          (driver/init-workspace-isolation! :sqlserver database ws)
          (jdbc/execute! user-spec [(str "CREATE TABLE " table " (id INT)")])
          (is (thrown-with-msg? Exception #"(?i)connection"
                                (jdbc/with-db-transaction [holder user-spec]
                                  ;; the insert's lock lasts until the transaction ends
                                  (jdbc/execute! holder [(str "INSERT INTO " table " VALUES (1)")])
                                  (let [destroyed (future (driver/destroy-workspace-isolation! :sqlserver database ws) :done)]
                                    (is (= :done (deref destroyed 60000 :timed-out)))
                                    (is (= {:logins 0, :users 0, :schemas 0} (principal-counts admin-spec ws))))))
              "teardown ended the holder's session, so its commit fails")
          (finally
            (driver/destroy-workspace-isolation! :sqlserver database ws)))))))

(deftest table-row-count-estimates-test
  (mt/test-driver :sqlserver
    (testing "describe-database gives venues its row count estimate, from sys.partitions"
      (let [tables (into [] (:tables (driver/describe-database :sqlserver (lib.metadata/database (mt/metadata-provider)))))
            venues (m/find-first (comp #{"venues"} :name) tables)]
        (is (= 100 (:estimated_row_count venues)))))
    (testing "when the estimates cannot be read, the tables come without them"
      (mt/with-dynamic-fn-redefs [sqlserver/query-row-count-estimates (fn [_conn] (throw (ex-info "no estimates" {})))]
        (let [tables (into [] (:tables (driver/describe-database :sqlserver (lib.metadata/database (mt/metadata-provider)))))]
          (is (seq tables))
          (is (not-any? #(contains? % :estimated_row_count) tables)))))))

(deftest row-count-estimates-count-a-nonclustered-index-once-test
  (mt/test-driver :sqlserver
    (let [database (lib.metadata/database (mt/metadata-provider))
          spec     (sql-jdbc.conn/db->pooled-connection-spec database)]
      (try
        (jdbc/execute! spec ["CREATE TABLE dbo.row_count_indexed (id INT PRIMARY KEY CLUSTERED, v INT)"])
        (jdbc/execute! spec ["CREATE NONCLUSTERED INDEX row_count_indexed_v ON dbo.row_count_indexed (v)"])
        (jdbc/execute! spec ["INSERT INTO dbo.row_count_indexed VALUES (1, 1), (2, 2), (3, 3)"])
        (let [table (m/find-first (comp #{"row_count_indexed"} :name)
                                  (into [] (:tables (driver/describe-database :sqlserver database))))]
          (testing "premise: the table is listed"
            (is (some? table)))
          (testing "A table with a nonclustered index gets the rows of its clustered index only"
            (is (= 3 (:estimated_row_count table)))))
        (finally
          (jdbc/execute! spec ["DROP TABLE IF EXISTS dbo.row_count_indexed"]))))))

(deftest row-count-estimates-query-has-a-time-limit-test
  (testing "The estimate query is sent with a 15 second limit"
    (let [opts (atom nil)]
      (mt/with-dynamic-fn-redefs [jdbc/query (fn [_db _sql-params & [options]] (reset! opts options) [])]
        (#'sqlserver/query-row-count-estimates nil))
      (is (= 15 (:timeout @opts))))))

(deftest ^:parallel table-row-count-estimates-feature-test
  (testing "SQL Server declares row count estimates"
    (is (true? (driver/database-supports? :sqlserver :metadata/table-row-count-estimates nil)))))

(driver/register! ::sqlserver-child, :parent :sqlserver)

(deftest ^:parallel table-random-sample-feature-test
  (testing "SQL Server declares the better sample"
    (is (true? (driver/database-supports? :sqlserver :table-random-sample nil))))
  (testing "a child of :sqlserver does not inherit it, since its engine may have no TABLESAMPLE"
    (is (false? (driver/database-supports? ::sqlserver-child :table-random-sample nil)))))

(defn- do-with-revoke-fixture!
  "Calls `f` with a provisioned workspace that has been granted schema `:b`, which holds a table `t` of one row, and with
  two database users without a login: `:grantor` and `:harmless`. Each name holds a per-run id. Tears everything down
  afterwards."
  [f]
  (let [{:keys [database ws admin-spec] :as fixture} (workspace-isolation-fixture)
        run-id   (subs (str (random-uuid)) 0 8)
        b        (str "mb_revoke_b_" run-id)
        grantor  (str "mb_revoke_grantor_" run-id)
        harmless (str "mb_revoke_harmless_" run-id)
        table    (format "[%s].[t]" b)]
    (try
      (jdbc/execute! admin-spec [(format "CREATE SCHEMA [%s]" b)])
      (jdbc/execute! admin-spec [(str "CREATE TABLE " table " (id INT)")])
      (jdbc/execute! admin-spec [(str "INSERT INTO " table " VALUES (1)")])
      (doseq [u [grantor harmless]]
        (jdbc/execute! admin-spec [(format "CREATE USER [%s] WITHOUT LOGIN" u)]))
      (driver/init-workspace-isolation! :sqlserver database ws)
      (driver/grant-workspace-read-access! :sqlserver database ws [b])
      (f (assoc fixture :user (-> ws :database_details :user) :b b :table table :grantor grantor :harmless harmless))
      (finally
        (try (driver/destroy-workspace-isolation! :sqlserver database ws) (catch Exception _ nil))
        (doseq [sql [(format "DROP TABLE IF EXISTS %s" table)
                     (format "DROP SCHEMA IF EXISTS [%s]" b)
                     (format "DROP USER IF EXISTS [%s]" grantor)
                     (format "DROP USER IF EXISTS [%s]" harmless)]]
          (try (jdbc/execute! admin-spec [sql]) (catch Exception _ nil)))))))

(defn- revoke-b!
  "The revoke of `schemas` (default: the fixture's `:b`): nil when it returns, the `ExceptionInfo` when it refuses."
  ([fixture] (revoke-b! fixture [(:b fixture)]))
  ([{:keys [database ws]} schemas]
   (try
     (driver/revoke-workspace-read-access! :sqlserver database ws schemas)
     (catch clojure.lang.ExceptionInfo e e))))

(defn- read-b
  "As the workspace user, reads B's table: the rows, or the `SQLException` that refuses the read. With `as-user`, reads
  after EXECUTE AS USER in the same session."
  ([fixture] (read-b fixture nil))
  ([{:keys [user-spec table]} as-user]
   (try
     (jdbc/with-db-transaction [conn user-spec]
       (when as-user
         (jdbc/execute! conn [(format "EXECUTE AS USER = '%s'" as-user)]))
       (try
         (jdbc/query conn [(str "SELECT id FROM " table)])
         (finally
           (when as-user
             (jdbc/execute! conn ["REVERT"])))))
     (catch java.sql.SQLException e e))))

(defn- denied? [read-result]
  (instance? java.sql.SQLException read-result))

(defn- run-as!
  "Runs `sql` as the database user `grantor`, as the 412 tells that grantor to."
  [admin-spec grantor sql]
  (jdbc/execute! admin-spec [(format "EXECUTE AS USER = '%s'; %s; REVERT;" grantor sql)]))

(deftest ^:synchronized revoke-workspace-read-access-refuses-a-permission-another-grantor-made-test
  (mt/test-driver :sqlserver
    (testing "a SELECT another grantor gave the workspace user survives the admin's REVOKE, so revoke throws a 412 naming the grantor and its statement"
      (do-with-revoke-fixture!
       (fn [{:keys [user admin-spec b table grantor] :as fixture}]
         (let [statement (format "REVOKE SELECT ON OBJECT::[%s].[t] FROM [%s]" b user)]
           (jdbc/execute! admin-spec [(format "GRANT SELECT ON OBJECT::%s TO [%s] WITH GRANT OPTION" table grantor)])
           (run-as! admin-spec grantor (format "GRANT SELECT ON OBJECT::%s TO [%s]" table user))
           (let [e (revoke-b! fixture)]
             (is (= {:status-code 412, :user user} (ex-data e)))
             (is (str/includes? (ex-message e) (format "as [%s]: %s" grantor statement))))
           (testing "the schema-wide SELECT the admin granted is revoked"
             (is (= [] (jdbc/query admin-spec [(str "SELECT 1 FROM sys.database_permissions "
                                                    "WHERE grantee_principal_id = DATABASE_PRINCIPAL_ID(?) "
                                                    "AND class = 3 AND major_id = SCHEMA_ID(?)")
                                               user b]))))
           (testing "once the grantor runs the message's statement, revoke succeeds and the user cannot read the table"
             (run-as! admin-spec grantor statement)
             (is (nil? (revoke-b! fixture)))
             (is (denied? (read-b fixture))))
           (testing "a SELECT on the whole database reads the schema too, so revoke takes it"
             (jdbc/execute! admin-spec [(format "GRANT SELECT TO [%s]" user)])
             (is (= [{:id 1}] (read-b fixture)) "premise: it reads the table")
             (is (nil? (revoke-b! fixture)))
             (is (denied? (read-b fixture))))))))))

(deftest ^:synchronized revoke-workspace-read-access-with-database-control-test
  (mt/test-driver :sqlserver
    (testing "CONTROL on the whole database reads every schema: a remove of a real schema reports it, and a remove of a schema that does not exist does not"
      (do-with-revoke-fixture!
       (fn [{:keys [user admin-spec b] :as fixture}]
         (jdbc/execute! admin-spec [(format "GRANT CONTROL TO [%s]" user)])
         (try
           (testing "a schema that does not exist: nothing reads it, so the revoke returns"
             (is (nil? (revoke-b! fixture [(str b "_missing")]))))
           (testing "a real schema: 412 that says CONTROL is not taken away, names its grantor, and names no other"
             (let [e (revoke-b! fixture)]
               (is (= {:status-code 412, :user user} (ex-data e)))
               (is (str/includes? (ex-message e) "a remove does not take them away"))
               (is (str/includes? (ex-message e) (format "as [dbo]: REVOKE CONTROL FROM [%s]" user)))
               (is (str/includes? (ex-message e) "To keep the schema, add it again."))
               (is (not (str/includes? (ex-message e) "Other users granted these")))))
           (finally
             (try (jdbc/execute! admin-spec [(format "REVOKE CONTROL FROM [%s]" user)]) (catch Exception _ nil)))))))))

(deftest ^:synchronized revoke-workspace-read-access-reports-impersonate-or-control-on-a-user-test
  (mt/test-driver :sqlserver
    (doseq [permission ["IMPERSONATE" "CONTROL"]]
      (testing (format "%s on a user who reads B lets the workspace user read B as that user, so a remove of B is a 412" permission)
        (do-with-revoke-fixture!
         (fn [{:keys [user admin-spec] :as fixture}]
           (jdbc/execute! admin-spec [(format "GRANT %s ON USER::dbo TO [%s]" permission user)])
           (testing "premise: through dbo, the workspace user reads B"
             (is (= [{:id 1}] (read-b fixture "dbo"))))
           (let [e (revoke-b! fixture)]
             (is (= {:status-code 412, :user user} (ex-data e)))
             (is (str/includes? (ex-message e) (format "as [dbo]: REVOKE %s ON USER::[dbo] FROM [%s]" permission user))))
           (testing "the schema's own grant is revoked"
             (is (denied? (read-b fixture))))))))))

(deftest ^:synchronized revoke-workspace-read-access-refuses-impersonation-of-a-user-who-reads-nothing-test
  (mt/test-driver :sqlserver
    (testing "IMPERSONATE on a user who cannot read B is still a 412: the driver does not work out what that user reads, so the message says the workspace user may read B"
      (do-with-revoke-fixture!
       (fn [{:keys [user admin-spec harmless] :as fixture}]
         (jdbc/execute! admin-spec [(format "GRANT IMPERSONATE ON USER::[%s] TO [%s]" harmless user)])
         (testing "premise: through that user, the workspace user cannot read B"
           (is (denied? (read-b fixture harmless))))
         (let [e (revoke-b! fixture)]
           (is (= 412 (:status-code (ex-data e))))
           (is (str/includes? (ex-message e) "may still read a schema to remove"))
           ;; SQL Server records a permission that the admin login grants on a user as granted by the user's owner,
           ;; and a database user owns itself
           (is (str/includes? (ex-message e) (format "as [%s]: REVOKE IMPERSONATE ON USER::[%s] FROM [%s]"
                                                     harmless harmless user))))
         (testing "once the IMPERSONATE is revoked, the revoke returns"
           (jdbc/execute! admin-spec [(format "REVOKE IMPERSONATE ON USER::[%s] FROM [%s]" harmless user)])
           (is (nil? (revoke-b! fixture)))
           (is (denied? (read-b fixture)))))))))

(deftest ^:synchronized revoke-workspace-read-access-names-the-grantor-of-a-kept-permission-test
  (mt/test-driver :sqlserver
    (testing "an IMPERSONATE that another user granted is listed with that grantor, whose statement takes it away"
      (do-with-revoke-fixture!
       (fn [{:keys [user admin-spec grantor] :as fixture}]
         (let [statement (format "REVOKE IMPERSONATE ON USER::[dbo] FROM [%s]" user)]
           (jdbc/execute! admin-spec [(format "GRANT IMPERSONATE ON USER::dbo TO [%s] WITH GRANT OPTION" grantor)])
           (try
             (run-as! admin-spec grantor (format "GRANT IMPERSONATE ON USER::dbo TO [%s]" user))
             (let [e (revoke-b! fixture)]
               (is (= 412 (:status-code (ex-data e))))
               (is (str/includes? (ex-message e) (format "as [%s]: %s" grantor statement))))
             (testing "the grantor's statement takes it away, and the revoke returns"
               (run-as! admin-spec grantor statement)
               (is (nil? (revoke-b! fixture)))
               (is (denied? (read-b fixture "dbo"))))
             (finally
               (jdbc/execute! admin-spec [(format "REVOKE IMPERSONATE ON USER::dbo FROM [%s] CASCADE" grantor)])))))))))

(deftest ^:synchronized revoke-workspace-read-access-names-the-grantor-of-a-schema-or-database-select-test
  (mt/test-driver :sqlserver
    (doseq [[on revoke-on] [[(fn [b] (format " ON SCHEMA::[%s]" b)) "a SELECT on B"]
                            [(constantly "") "a SELECT on the whole database"]]]
      (testing (str revoke-on " that another user granted survives the revoke, so the 412 names that grantor and its statement")
        (do-with-revoke-fixture!
         (fn [{:keys [user admin-spec b grantor] :as fixture}]
           (jdbc/execute! admin-spec [(format "GRANT SELECT%s TO [%s] WITH GRANT OPTION" (on b) grantor)])
           (try
             (run-as! admin-spec grantor (format "GRANT SELECT%s TO [%s]" (on b) user))
             (let [e (revoke-b! fixture)]
               (testing "premise: the grant still reads B"
                 (is (= [{:id 1}] (read-b fixture))))
               (is (= 412 (:status-code (ex-data e))))
               (is (str/includes? (ex-message e) (format "as [%s]: REVOKE SELECT%s FROM [%s]" grantor (on b) user))))
             (finally
               (jdbc/execute! admin-spec [(format "REVOKE SELECT%s FROM [%s] CASCADE" (on b) grantor)])))))))))

(deftest ^:synchronized revoke-workspace-read-access-takes-every-grant-the-admin-made-test
  (mt/test-driver :sqlserver
    (doseq [[grant role] [["GRANT SELECT (id) ON OBJECT::[%s].[t] TO [%s]" "a SELECT on one column"]
                          ["GRANT SELECT ON SCHEMA::[%s] TO [%s] WITH GRANT OPTION" "a SELECT held WITH GRANT OPTION, which needs CASCADE"]
                          ["GRANT SELECT ON OBJECT::[%s].[*] TO [%s]" "a SELECT on a table named *"]]]
      (testing (str role " is revoked, and the revoke returns")
        (do-with-revoke-fixture!
         (fn [{:keys [user admin-spec b harmless] :as fixture}]
           (jdbc/execute! admin-spec [(format "CREATE TABLE [%s].[*] (id INT)" b)])
           (jdbc/execute! admin-spec [(format "REVOKE SELECT ON SCHEMA::[%s] FROM [%s]" b user)])
           (jdbc/execute! admin-spec [(format grant b user)])
           (when (str/includes? grant "GRANT OPTION")
             ;; passed on, so its REVOKE fails without CASCADE
             (run-as! admin-spec user (format "GRANT SELECT ON SCHEMA::[%s] TO [%s]" b harmless)))
           (try
             (let [table (if (str/includes? grant "[*]") (format "[%s].[*]" b) (format "[%s].[t]" b))]
               (testing "premise: the grant reads B"
                 (is (some? (jdbc/query (:user-spec fixture) [(str "SELECT id FROM " table)]))))
               (is (nil? (revoke-b! fixture)))
               (is (thrown? java.sql.SQLException (jdbc/query (:user-spec fixture) [(str "SELECT id FROM " table)]))))
             (finally
               (jdbc/execute! admin-spec [(format "DROP TABLE IF EXISTS [%s].[*]" b)])))))))))

(deftest ^:synchronized revoke-workspace-read-access-takes-a-database-wide-execute-test
  (mt/test-driver :sqlserver
    (testing "EXECUTE on the whole database runs a procedure and a function in B that read B's table, so the revoke takes it"
      (do-with-revoke-fixture!
       (fn [{:keys [user admin-spec user-spec b table] :as fixture}]
         (let [procedure (format "[%s].[p_read]" b)
               function  (format "[%s].[f_read]" b)
               call-both (fn []
                           [(try (jdbc/query user-spec [(str "EXEC " procedure)])
                                 (catch java.sql.SQLException e e))
                            (try (jdbc/query user-spec [(format "SELECT %s() AS id" function)])
                                 (catch java.sql.SQLException e e))])]
           (try
             (jdbc/execute! admin-spec [(format "CREATE PROCEDURE %s AS SELECT id FROM %s" procedure table)])
             (jdbc/execute! admin-spec [(format "CREATE FUNCTION %s() RETURNS INT AS BEGIN RETURN (SELECT TOP 1 id FROM %s) END"
                                                function table)])
             (jdbc/execute! admin-spec [(format "REVOKE SELECT ON SCHEMA::[%s] FROM [%s]" b user)])
             (jdbc/execute! admin-spec [(format "GRANT EXECUTE TO [%s]" user)])
             (testing "premise: the procedure and the function read B"
               (is (= [[{:id 1}] [{:id 1}]] (call-both))))
             (is (nil? (revoke-b! fixture)))
             (is (every? denied? (call-both)))
             (finally
               (try (jdbc/execute! admin-spec [(format "REVOKE EXECUTE FROM [%s]" user)]) (catch Exception _ nil))
               (doseq [sql [(str "DROP PROCEDURE IF EXISTS " procedure) (str "DROP FUNCTION IF EXISTS " function)]]
                 (try (jdbc/execute! admin-spec [sql]) (catch Exception _ nil)))))))))))

(deftest ^:synchronized revoke-workspace-read-access-matches-names-as-the-database-does-test
  (mt/test-driver :sqlserver
    (testing "on a database whose collation ignores letter case, a remove of the schema's name in upper case revokes it"
      (do-with-revoke-fixture!
       (fn [{:keys [admin-spec b] :as fixture}]
         (testing "premise: the database resolves names without regard to case"
           (is (str/includes? (:c (first (jdbc/query admin-spec ["SELECT CONVERT(varchar(100), DATABASEPROPERTYEX(DB_NAME(), 'Collation')) AS c"])))
                              "_CI_")))
         (is (= [{:id 1}] (read-b fixture)))
         (is (nil? (revoke-b! fixture [(u/upper-case-en b)])))
         (is (denied? (read-b fixture))))))))

(defn- call-under-another-sessions-lock!
  "Calls `thunk` in a future while another session holds an uncommitted `GRANT SELECT ON SCHEMA::<b>` to the user
  `harmless`. Returns `{:ms :outcome}`: the milliseconds until `thunk` ended, and what it returned or threw, or
  `:still-waiting` after 40 seconds. Rolls the other session back however `thunk` ends, then waits at most 60 seconds
  more for `thunk`."
  [{:keys [admin-spec b harmless]} thunk]
  (let [call (atom nil)]
    (try
      (jdbc/with-db-transaction [blocker admin-spec]
        (jdbc/db-set-rollback-only! blocker)
        (jdbc/execute! blocker [(format "GRANT SELECT ON SCHEMA::[%s] TO [%s]" b harmless)])
        (let [timer  (u/start-timer)
              result (deref (reset! call (future (try (thunk) (catch Throwable e e)))) 40000 :still-waiting)]
          {:ms (u/since-ms timer) :outcome result}))
      (finally
        (some-> @call (deref 60000 nil))))))

(defn- lock-timeouts-after-each-connection!
  "Calls `thunk`, and reads `@@LOCK_TIMEOUT` of each connection that a driver method takes once the method is done with
  it. Returns `[result lock-timeouts]`."
  [thunk]
  (let [seen   (atom [])
        orig   sql-jdbc.execute/do-with-connection-with-options
        result (with-redefs [sql-jdbc.execute/do-with-connection-with-options
                             (fn [driver db options f]
                               (orig driver db options
                                     (fn [^java.sql.Connection conn]
                                       (try
                                         (f conn)
                                         (finally
                                           (swap! seen conj (:t (first (jdbc/query {:connection conn}
                                                                                   ["SELECT @@LOCK_TIMEOUT AS t"])))))))))]
                 (thunk))]
    [result @seen]))

(deftest ^:synchronized workspace-grant-and-revoke-bound-their-lock-wait-test
  (mt/test-driver :sqlserver
    (testing "behind another session's lock on B, the grant and the revoke each answer 409 within the 30-second lock timeout, and leave their connection's lock timeout at -1"
      (do-with-revoke-fixture!
       (fn [{:keys [database ws b] :as fixture}]
         ;; the fixture granted B, and a refused grant or revoke leaves that grant as it is
         (doseq [[role thunk] [["the grant" #(driver/grant-workspace-read-access! :sqlserver database ws [b])]
                               ["the revoke" #(revoke-b! fixture)]]]
           (testing role
             (let [[{:keys [ms outcome]} lock-timeouts]
                   (lock-timeouts-after-each-connection! #(call-under-another-sessions-lock! fixture thunk))]
               (is (= 409 (:status-code (ex-data outcome))) (pr-str outcome))
               (is (< ms 40000))
               (is (= [-1] lock-timeouts)))))
         (testing "without another session's lock, the revoke returns and resets the lock timeout"
           (is (= [nil [-1]] (lock-timeouts-after-each-connection! #(revoke-b! fixture))))))))))

(deftest table-sample-compile-test
  (mt/test-driver :sqlserver
    (testing "a stage with :table-sample reads the source table with TABLESAMPLE SYSTEM"
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/limit 10)
                      (lib/with-table-sample {:percent 2.5}))]
        (is (re-find #"FROM \"dbo\"\.\"venues\" TABLESAMPLE SYSTEM \(2\.5 PERCENT\)"
                     (:query (qp.compile/compile query))))))
    (testing "a very small percent is a plain decimal"
      (let [mp    (mt/metadata-provider)
            query (-> (lib/query mp (lib.metadata/table mp (mt/id :venues)))
                      (lib/with-table-sample {:percent 5.0E-5}))]
        (is (re-find #"TABLESAMPLE SYSTEM \(0\.00005 PERCENT\)"
                     (:query (qp.compile/compile query))))))))

(deftest table-random-sample-test
  (mt/test-driver :sqlserver
    ;; sync reads samples with no user; the namespace fixture may bind a user who is not an admin
    (mt/with-test-user :crowberto
      (let [table  (t2/select-one :model/Table :id (mt/id :venues))
            fields [(t2/select-one :model/Field :id (mt/id :venues :name))]
            sample #(table-rows-sample-test/table-random-sample-with-sqls :sqlserver table fields %)]
        (testing "the driver reads a block sample of about the sample size, with a limit it does not usually reach"
          (is (driver.u/supports? :sqlserver :table-random-sample (mt/db)))
          (let [{:keys [method fraction result sqls]} (sample {:rows 100 :row-count 100})]
            (is (= :block method))
            (is (= 1.0 fraction))
            (is (=? [#"(?s)SELECT TOP\(200\) .*TABLESAMPLE SYSTEM \(100 PERCENT\).*"] sqls))
            (is (= 100 (count result)))))
        (testing "the driver declines, so that sync reads the first rows, when there is no row count estimate"
          (is (= {:method :first-rows :sqls []} (sample {:rows 100 :row-count nil}))))))))

(defn- numbers-sql
  "A query of the numbers 1 to `n`, as the column `n`."
  [n]
  (str "SELECT TOP " n " ROW_NUMBER() OVER (ORDER BY (SELECT NULL)) AS n"
       " FROM sys.all_objects a CROSS JOIN sys.all_objects b"))

(defn- do-with-table!
  "Create the table `dbo.<table-name>` with the column definitions `columns`, call `(f database spec)` with the Lib
  database and a spec, and drop the table."
  [table-name columns f]
  (let [database (lib.metadata/database (mt/metadata-provider))
        spec     (sql-jdbc.conn/db->pooled-connection-spec database)
        drop!    #(jdbc/execute! spec [(str "DROP TABLE IF EXISTS dbo." table-name)])]
    (drop!)
    (jdbc/execute! spec [(str "CREATE TABLE dbo." table-name " (" columns ")")])
    (try
      (f database spec)
      (finally
        (drop!)))))

(defn- table-statistics-of
  "The `:fields` of the answer of `table-statistics` for the columns `columns` of `dbo.<table-name>`, by column name.
  `opts` are the method's options, `{:max-cost :metadata}` by default."
  ([database table-name columns]
   (table-statistics-of database table-name columns {:max-cost :metadata}))
  ([database table-name columns opts]
   (mt/with-temp [:model/Table table {:db_id (u/the-id database) :name table-name :schema "dbo"}]
     (let [fields (t2/insert-returning-instances! :model/Field
                                                  (for [column columns]
                                                    (merge (mt/with-temp-defaults :model/Field)
                                                           {:table_id (:id table) :name column})))]
       (update-keys (:fields (driver/table-statistics :sqlserver database table fields opts))
                    (u/index-by :id :name fields))))))

(defn- global-of
  "The `:global` fingerprint of each column of `answers`, the result of [[table-statistics-of]]."
  [answers]
  (update-vals answers #(get-in % [:fingerprint :global])))

(defn- do-with-sightings!
  "Create the table `dbo.kb_sightings` with 1,000 rows, `id` the key and `flock` with 9 values and NULL in a tenth of
  the rows, with full statistics on both when `statistics?`, and call `(f database spec)`."
  [statistics? f]
  (do-with-table!
   "kb_sightings" "id INT PRIMARY KEY, flock INT NULL"
   (fn [database spec]
     (jdbc/execute! spec [(str "INSERT INTO dbo.kb_sightings SELECT n, CASE WHEN n % 10 = 0 THEN NULL ELSE n % 10 END"
                               " FROM (" (numbers-sql 1000) ") x")])
     (when statistics?
       (jdbc/execute! spec ["CREATE STATISTICS kb_sightings_flock ON dbo.kb_sightings (flock) WITH FULLSCAN"])
       (jdbc/execute! spec ["UPDATE STATISTICS dbo.kb_sightings WITH FULLSCAN"]))
     (f database spec))))

(defn- insert-flock-42!
  "Insert 50 rows with a tenth value of `flock`, 42, into `dbo.kb_sightings`."
  [spec]
  (jdbc/execute! spec [(str "INSERT INTO dbo.kb_sightings SELECT 1000 + n, 42 FROM (" (numbers-sql 50) ") x")]))

(deftest table-statistics-test
  (mt/test-driver :sqlserver
    (is (driver.u/supports? :sqlserver :table-statistics (mt/db)))
    (testing "the histograms of full-scan statistics: distinct counts and nil fractions"
      (do-with-sightings!
       true
       (fn [database _spec]
         (let [answers (table-statistics-of database "kb_sightings" ["id" "flock"])]
           (is (mr/validate [:map-of :string ::driver/table-statistics.field] answers))
           (is (= {"id"    {:distinct-count 1000 :nil% 0.0}
                   ;; a distinct count that counts NULL as a value, as a sample does
                   "flock" {:distinct-count 10 :nil% 0.1}}
                  (global-of answers)))
           (is (= {:source :catalog :kind :estimate} (get-in answers ["flock" :origin])))))))))

(deftest table-statistics-wants-test
  (mt/test-driver :sqlserver
    (testing "nothing that is not wanted: the method gives no row count"
      (do-with-sightings!
       true
       (fn [database _spec]
         (let [answer (fn [want]
                        (mt/with-temp [:model/Table table {:db_id (mt/id) :name "kb_sightings" :schema "dbo"}
                                       :model/Field id    {:table_id (:id table) :name "id"}]
                          (driver/table-statistics :sqlserver database table [id] {:max-cost :metadata :want want})))]
           (is (= {} (answer #{:row-count})))
           (is (= {} (answer #{:values})))
           (is (= #{:fields} (set (keys (answer #{:fingerprint})))))))))))

(deftest table-statistics-of-the-statistic-that-read-the-most-rows-test
  (mt/test-driver :sqlserver
    (testing "a column with two statistics: the one that read the most rows"
      (testing "when it is the newer one"
        (do-with-sightings!
         true
         (fn [database spec]
           ;; 50 more rows leave the first statistic fresh, and the second one counts them
           (insert-flock-42! spec)
           (jdbc/execute! spec ["CREATE STATISTICS kb_sightings_flock2 ON dbo.kb_sightings (flock) WITH FULLSCAN"])
           (is (= 11 (get-in (global-of (table-statistics-of database "kb_sightings" ["flock"]))
                             ["flock" :distinct-count]))))))
      (testing "when it is the older one"
        (do-with-sightings!
         true
         (fn [database spec]
           ;; the newer statistic reads 1,000 rows; after 50 more rows, the older one reads 1,050
           (jdbc/execute! spec ["CREATE STATISTICS kb_sightings_flock2 ON dbo.kb_sightings (flock) WITH FULLSCAN"])
           (insert-flock-42! spec)
           (jdbc/execute! spec ["UPDATE STATISTICS dbo.kb_sightings kb_sightings_flock WITH FULLSCAN"])
           (is (= 11 (get-in (global-of (table-statistics-of database "kb_sightings" ["flock"]))
                             ["flock" :distinct-count])))))))))

(deftest table-statistics-of-a-column-without-statistics-test
  (mt/test-driver :sqlserver
    (testing "a column with no statistics: nothing for it"
      (do-with-sightings!
       false
       (fn [database _spec]
         (is (= {} (table-statistics-of database "kb_sightings" ["flock"]))))))))

(deftest table-statistics-of-stale-statistics-test
  (mt/test-driver :sqlserver
    (testing "a statistic with half of its rows changed since it was updated: nothing for its column"
      (do-with-sightings!
       true
       (fn [database spec]
         (jdbc/execute! spec ["UPDATE dbo.kb_sightings SET flock = 1 WHERE id <= 500"])
         (let [answers (table-statistics-of database "kb_sightings" ["id" "flock"])]
           (is (not (contains? answers "flock")))
           (testing "SQL Server counts the changes for each statistic, so the key's statistic is still fresh"
             (is (= 1000 (get-in (global-of answers) ["id" :distinct-count]))))))))))

(deftest table-statistics-freshness-limit-test
  (mt/test-driver :sqlserver
    (testing "a statistic with at most 10% of its rows changed is used, and one with more is not"
      (do-with-sightings!
       true
       (fn [database spec]
         (let [flock-distinct-count #(get-in (global-of (table-statistics-of database "kb_sightings" ["flock"]))
                                             ["flock" :distinct-count])]
           (jdbc/execute! spec ["UPDATE dbo.kb_sightings SET flock = 1 WHERE id <= 100"])
           (testing "100 of 1,000 rows changed"
             (is (= 10 (flock-distinct-count))))
           (jdbc/execute! spec ["UPDATE dbo.kb_sightings SET flock = 1 WHERE id = 101"])
           (testing "101 of 1,000 rows changed"
             (is (nil? (flock-distinct-count))))))))))

(defn- do-with-nests!
  "Create the table `dbo.kb_nests` with 1,000 rows, the clustered key `(colony, id)` and a filtered unique index on
  `ring`, with full statistics, and call `(f database spec)`."
  [f]
  (do-with-table!
   "kb_nests" (str "id INT NOT NULL, colony INT NOT NULL, ring VARCHAR(20) NULL,"
                   " CONSTRAINT kb_nests_pk PRIMARY KEY CLUSTERED (colony, id)")
   (fn [database spec]
     (jdbc/execute! spec [(str "INSERT INTO dbo.kb_nests SELECT n, n % 4,"
                               " CASE WHEN n % 4 = 0 THEN NULL ELSE CONCAT('r', n) END"
                               " FROM (" (numbers-sql 1000) ") x")])
     (jdbc/execute! spec ["CREATE UNIQUE INDEX kb_nests_ring ON dbo.kb_nests (ring) WHERE ring IS NOT NULL"])
     (jdbc/execute! spec ["UPDATE STATISTICS dbo.kb_nests WITH FULLSCAN"])
     (f database spec))))

(deftest table-statistics-of-a-clustered-key-test
  (mt/test-driver :sqlserver
    (testing "a clustered key's statistic is of its first key column, not of the first column of the table"
      (do-with-nests!
       (fn [database _spec]
         (is (= {"colony" 4}
                (update-vals (global-of (table-statistics-of database "kb_nests" ["id" "colony"]))
                             :distinct-count))))))))

(deftest table-statistics-of-a-filtered-statistic-test
  (mt/test-driver :sqlserver
    (testing "a filtered statistic, which covers only some rows, is not used"
      (do-with-nests!
       (fn [database _spec]
         (is (= {} (table-statistics-of database "kb_nests" ["ring"]))))))))

(deftest table-statistics-of-types-that-sql-variant-cannot-hold-test
  (mt/test-driver :sqlserver
    (testing "a column of a type that `sql_variant` cannot hold: its histogram keys are not NULL"
      (do-with-table!
       "kb_feathers" "id INT PRIMARY KEY, color VARCHAR(MAX) NULL, molt HIERARCHYID NULL"
       (fn [database spec]
         (jdbc/execute! spec [(str "INSERT INTO dbo.kb_feathers SELECT n,"
                                   " CASE WHEN n % 10 = 0 THEN NULL ELSE CONCAT('c', n % 7) END,"
                                   " CASE WHEN n % 10 = 0 THEN NULL ELSE hierarchyid::Parse(CONCAT('/', n % 4, '/')) END"
                                   " FROM (" (numbers-sql 1000) ") x")])
         (jdbc/execute! spec ["CREATE STATISTICS kb_feathers_color ON dbo.kb_feathers (color) WITH FULLSCAN"])
         (jdbc/execute! spec ["CREATE STATISTICS kb_feathers_molt ON dbo.kb_feathers (molt) WITH FULLSCAN"])
         (is (= {"color" {:distinct-count 8 :nil% 0.1}
                 "molt"  {:distinct-count 5 :nil% 0.1}}
                (global-of (table-statistics-of database "kb_feathers" ["color" "molt"])))))))))

(deftest table-statistics-of-sampled-statistics-test
  (mt/test-driver :sqlserver
    (testing "a statistic created `WITH SAMPLE 5 PERCENT`"
      (do-with-table!
       "kb_migrations" "id INT PRIMARY KEY, flock INT NULL, pad CHAR(200) NOT NULL DEFAULT 'x'"
       (fn [database spec]
         (let [properties (fn [stats-name]
                            (first (jdbc/query spec [(str "SELECT sp.rows, sp.rows_sampled FROM sys.stats s"
                                                          " CROSS APPLY sys.dm_db_stats_properties(s.object_id,"
                                                          " s.stats_id) sp WHERE s.name = ?")
                                                     stats-name])))]
           (jdbc/execute! spec [(str "INSERT INTO dbo.kb_migrations (id, flock)"
                                     " SELECT n, CASE WHEN n % 10 = 0 THEN NULL ELSE n % 10 END"
                                     " FROM (" (numbers-sql 200000) ") x")])
           (jdbc/execute! spec [(str "CREATE STATISTICS kb_migrations_flock ON dbo.kb_migrations (flock)"
                                     " WITH SAMPLE 5 PERCENT")])
           (jdbc/execute! spec ["CREATE STATISTICS kb_migrations_id ON dbo.kb_migrations (id) WITH FULLSCAN"])
           (testing "premise: the statistic of `flock` read a sample of the rows, and the one of `id` read them all"
             (is (< (:rows_sampled (properties "kb_migrations_flock")) 200000))
             (is (= {:rows 200000 :rows_sampled 200000} (properties "kb_migrations_id"))))
           (let [answers                     (table-statistics-of database "kb_migrations" ["id" "flock"])
                 {:keys [distinct-count nil%]} (get (global-of answers) "flock")]
             (is (= 10 distinct-count))
             (is (< 0.09 nil% 0.11))
             (testing "the origin of a statistic built from a sample of the rows is sampled"
               (is (= {:source :catalog :kind :sampled} (get-in answers ["flock" :origin]))))
             (testing "the origin of a statistic built from all the rows is an estimate"
               (is (= {:source :catalog :kind :estimate} (get-in answers ["id" :origin])))))))))))

(deftest table-statistics-of-memory-optimized-tables-test
  (mt/test-driver :sqlserver
    (testing "a memory-optimized table, whose change counter a restart of the database resets: nothing"
      (let [db-name (str "kb_memory_" (subs (str (random-uuid)) 0 8))
            spec    (sql-jdbc.conn/db->pooled-connection-spec (lib.metadata/database (mt/metadata-provider)))]
        (jdbc/execute! spec [(str "CREATE DATABASE " db-name)] {:transaction? false})
        (try
          (jdbc/execute! spec [(str "ALTER DATABASE " db-name " ADD FILEGROUP kb_mod CONTAINS MEMORY_OPTIMIZED_DATA")]
                         {:transaction? false})
          (jdbc/execute! spec [(str "DECLARE @path NVARCHAR(400) ="
                                    " CAST(SERVERPROPERTY('InstanceDefaultDataPath') AS NVARCHAR(400)) + N'" db-name "';"
                                    " EXEC (N'ALTER DATABASE " db-name " ADD FILE (NAME = ''kb_mod'', FILENAME = '''"
                                    " + @path + N''') TO FILEGROUP kb_mod')")]
                         {:transaction? false})
          (mt/with-temp [:model/Database {db-id :id} {:engine :sqlserver :details (assoc (:details (mt/db)) :db db-name)}]
            (let [database (mt/with-db (t2/select-one :model/Database :id db-id)
                             (lib.metadata/database (mt/metadata-provider)))
                  db-spec  (sql-jdbc.conn/db->pooled-connection-spec database)]
              (try
                (jdbc/execute! db-spec [(str "CREATE TABLE dbo.kb_roosts (id INT NOT NULL PRIMARY KEY NONCLUSTERED,"
                                             " perch INT NULL) WITH (MEMORY_OPTIMIZED = ON, DURABILITY = SCHEMA_ONLY)")]
                               {:transaction? false})
                (jdbc/execute! db-spec [(str "INSERT INTO dbo.kb_roosts SELECT n, n % 10 FROM (" (numbers-sql 1000) ") x")])
                (jdbc/execute! db-spec ["CREATE STATISTICS kb_roosts_perch ON dbo.kb_roosts (perch) WITH FULLSCAN"]
                               {:transaction? false})
                (testing "premise: the statistic has a histogram"
                  (is (seq (jdbc/query db-spec [(str "SELECT h.step_number FROM sys.stats s"
                                                     " CROSS APPLY sys.dm_db_stats_histogram(s.object_id, s.stats_id) h"
                                                     " WHERE s.name = 'kb_roosts_perch'")]))))
                (is (= {} (table-statistics-of database "kb_roosts" ["id" "perch"])))
                (finally
                  (sql-jdbc.conn/invalidate-pool-for-db! db-id)))))
          (finally
            (jdbc/execute! spec [(str "IF DB_ID('" db-name "') IS NOT NULL BEGIN"
                                      " ALTER DATABASE " db-name " SET SINGLE_USER WITH ROLLBACK IMMEDIATE;"
                                      " DROP DATABASE " db-name "; END")]
                           {:transaction? false})))))))

(deftest table-statistics-in-sync-fingerprints-test
  (mt/test-driver :sqlserver
    (testing "sync stores the statistic's distinct count of a column, which reads more rows than the sample"
      (do-with-table!
       "kb_flyways" "k INT PRIMARY KEY"
       (fn [_database spec]
         (jdbc/execute! spec [(str "INSERT INTO dbo.kb_flyways " (numbers-sql 20000))])
         (jdbc/execute! spec ["UPDATE STATISTICS dbo.kb_flyways WITH FULLSCAN"])
         ;; sync does not fingerprint a Field named `id` here, so the column is `k`
         (mt/with-temp [:model/Table table {:db_id (mt/id) :name "kb_flyways" :schema "dbo"}
                        :model/Field k     {:table_id (:id table) :name "k" :base_type :type/Integer
                                            :database_type "int"}]
           (binding [sync.fingerprint/*refingerprint?* true]
             (sync.fingerprint/fingerprint-table! table))
           (let [{:keys [fingerprint fingerprint_origin]} (first (field/with-fingerprint-origins
                                                                   [(t2/select-one :model/Field :id (:id k))]))]
             (testing "premise: the sample reads at most 10,000 rows, so it counts at most 10,000 values"
               (is (= 10000 table-rows-sample/max-sample-rows)))
             (is (= 20000 (get-in fingerprint [:global :distinct-count])))
             (is (contains? (set (map :part (:parts fingerprint_origin))) "global.distinct-count"))
             (is (every? #(= [:catalog :estimate] [(:source %) (:kind %)]) (:parts fingerprint_origin))))))))))

(defn- table-statistics-of-rows!
  "The `:global` fingerprints of `table-statistics`, by column name, for Fields named after the keys of `column->row`,
  when the statistics query returns the rows of `column->row`, each read in full and with no changes since it was
  built."
  [column->row]
  (let [fields (map-indexed (fn [i column] {:id (inc i) :name column}) (keys column->row))
        rows   (for [[column row] column->row]
                 (merge {:column-name column :rows-sampled (:rows row) :modification-counter 0} row))]
    (-> (with-redefs-fn {#'sqlserver/statistics-rows (constantly rows)}
          #(driver/table-statistics :sqlserver nil nil fields {:max-cost :metadata}))
        :fields
        (update-keys (u/index-by :id :name fields))
        global-of)))

(deftest table-statistics-of-numbers-outside-the-long-range-test
  (testing "a distinct count outside the range of a long: no answer for its column, and the other columns keep theirs"
    (is (= {"ok" {:distinct-count 10 :nil% 0.1}}
           (table-statistics-of-rows! {"huge" {:rows 1000 :distinct-count 1e19 :null-rows 5.0}
                                       "ok"   {:rows 1000 :distinct-count 9.0 :null-rows 100.0}})))))

(deftest table-statistics-of-numbers-that-do-not-fit-the-rows-test
  (testing "a column with more distinct values than non-NULL rows, or more NULL rows than rows: no answer for it"
    (is (= {"ok" {:distinct-count 10 :nil% 0.1}}
           (table-statistics-of-rows! {"distinct" {:rows 100 :distinct-count 500.0 :null-rows 0.0}
                                       "nulls"    {:rows 1000 :distinct-count 9.0 :null-rows 1500.0}
                                       "ok"       {:rows 1000 :distinct-count 9.0 :null-rows 100.0}})))))

(defn- do-with-temp-schema!
  "Calls `(f conn-spec)` with the schema `schema` in the test database, then drops the schema and its tables."
  [schema f]
  (let [conn-spec (driver/connection-spec :sqlserver (lib.metadata/database (mt/metadata-provider)))
        quoted    (partial sql.u/quote-name :sqlserver :table)]
    (jdbc/execute! conn-spec [(str "CREATE SCHEMA " (quoted schema))])
    (try
      (f conn-spec)
      (finally
        (doseq [{table :name} (jdbc/query conn-spec ["SELECT name FROM sys.tables WHERE schema_id = SCHEMA_ID(?)" schema])]
          (jdbc/execute! conn-spec [(str "DROP TABLE " (quoted schema table))]))
        (jdbc/execute! conn-spec [(str "DROP SCHEMA " (quoted schema))])))))

(deftest ^:synchronized rename-table-in-non-default-schema-test
  (mt/test-driver :sqlserver
    (doseq [[label schema from to] [["plain names" "rename_s" "old_t" "new_t"]
                                    ["names that need quoting" "rename-[s]'" "old-[t]'" "new-[t]'"]
                                    ["names outside the code page" "スキーマ" "古い" "新しい"]]
            :let [schema  (str schema (subs (str (random-uuid)) 0 8))
                  exists? #(driver/table-exists? :sqlserver (lib.metadata/database (mt/metadata-provider))
                                                 {:schema schema, :name %})]]
      (testing (str label ": a table outside the connection's default schema is renamed, and stays in its schema")
        (do-with-temp-schema!
         schema
         (fn [_conn-spec]
           (driver/create-table! :sqlserver (mt/id) (keyword schema from) {"id" "INT"} {})
           (is (nil? (try
                       (driver/rename-table! :sqlserver (mt/id) (keyword schema from) (keyword schema to))
                       nil
                       (catch java.sql.SQLException e
                         (ex-message e)))))
           (is (= {from false, to true}
                  {from (exists? from), to (exists? to)}))))))))

(deftest ^:synchronized rerun-table-transform-in-non-default-schema-test
  (mt/test-driver :sqlserver
    (testing "each run of a table transform replaces its target, also outside the connection's default schema"
      (let [schema (str "rerun_s" (subs (str (random-uuid)) 0 8))]
        (do-with-temp-schema!
         schema
         (fn [conn-spec]
           (doseq [run [1 2 3]]
             (driver/run-transform! :sqlserver
                                    {:database       (lib.metadata/database (mt/metadata-provider))
                                     :transform-type :table
                                     :conn-spec      conn-spec
                                     :query          {:query (format "SELECT %d AS run" run)}
                                     :output-schema  schema
                                     :output-table   (keyword schema "target")}
                                    {})
             (is (= [{:run run}]
                    (jdbc/query conn-spec [(format "SELECT run FROM %s.target" schema)]))))))))))

(deftest ^:synchronized full-incremental-run-onto-existing-table-in-non-default-schema-test
  (mt/test-driver :sqlserver
    (testing "a full run of an incremental transform replaces a target that exists, also outside the connection's default schema"
      (let [schema (str "incr_s" (subs (str (random-uuid)) 0 8))]
        (do-with-temp-schema!
         schema
         (fn [conn-spec]
           (driver/create-table! :sqlserver (mt/id) (keyword schema "target") {"run" "INT"} {})
           (let [{:keys [status error]} (transforms-base.i/execute-base!
                                         {:source                {:type  :query
                                                                  :query (lib/native-query (mt/metadata-provider) "SELECT 1 AS run")}
                                          :target                {:type "table-incremental", :schema schema, :name "target"}
                                          :full-incremental-run? true}
                                         {})]
             (is (= {:status :succeeded, :error nil}
                    {:status status, :error (some-> error ex-message)})))
           (is (= [{:run 1}]
                  (jdbc/query conn-spec [(format "SELECT run FROM %s.target" schema)])))))))))

(deftest ^:synchronized rename-table-keeps-names-outside-the-code-page-test
  (mt/test-driver :sqlserver
    (doseq [[label from to] [["a new name outside the code page" "old_t" "新しい"]
                             ["both names outside the code page" "古い" "新しい"]]
            :let [suffix    (subs (str (random-uuid)) 0 8)
                  from      (str from suffix)
                  to        (str to suffix)
                  db-id     (mt/id)
                  conn-spec (driver/connection-spec :sqlserver (lib.metadata/database (mt/metadata-provider)))
                  exists?   #(driver/table-exists? :sqlserver (lib.metadata/database (mt/metadata-provider))
                                                   {:schema "dbo", :name %})]]
      (testing label
        (driver/create-table! :sqlserver db-id (keyword "dbo" from) {"id" "INTEGER"} {})
        (try
          (driver/rename-table! :sqlserver db-id (keyword "dbo" from) (keyword "dbo" to))
          (is (= {from false, to true}
                 {from (exists? from), to (exists? to)}))
          (finally
            ;; A name that lost its characters to `?` still ends with the ASCII suffix.
            (doseq [{table-name :name} (jdbc/query conn-spec [(str "SELECT name FROM sys.tables"
                                                                   " WHERE schema_id = SCHEMA_ID('dbo') AND name LIKE ?")
                                                              (str "%" suffix)])]
              (driver/drop-table! :sqlserver db-id (keyword "dbo" table-name)))))))))

(deftest ^:synchronized create-schema-keeps-names-outside-the-code-page-test
  (mt/test-driver :sqlserver
    (testing "a schema whose name is outside the code page is made with that name"
      (let [suffix    (subs (str (random-uuid)) 0 8)
            schema    (str "日本" suffix)
            conn-spec (driver/connection-spec :sqlserver (lib.metadata/database (mt/metadata-provider)))
            ;; A name that lost its characters to `?` still ends with the ASCII suffix.
            schemas   #(set (map :name (jdbc/query conn-spec ["SELECT name FROM sys.schemas WHERE name LIKE ?"
                                                              (str "%" suffix)])))]
        (try
          (driver/create-schema-if-needed! :sqlserver conn-spec schema)
          (testing "and a second call finds it"
            (driver/create-schema-if-needed! :sqlserver conn-spec schema))
          (is (= #{schema} (schemas)))
          (finally
            (doseq [s (schemas)]
              (jdbc/execute! conn-spec [(str "DROP SCHEMA " (sql.u/quote-name :sqlserver :schema s))]))))))))
