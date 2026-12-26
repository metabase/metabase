(ns ^:mb/driver-tests metabase.driver.snowflake-test
  {:clj-kondo/config '{:linters {:deprecated-var {:exclude {metabase.test.data/mbql-query     {:namespaces [metabase.driver.snowflake-test]}
                                                            metabase.test.data/run-mbql-query {:namespaces [metabase.driver.snowflake-test]}}}}}}
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clj-http.client :as http]
   [clojure.data :as data]
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [clojure.tools.reader.edn :as edn]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.snowflake :as driver.snowflake]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as driver.sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.parameters.substitution :as sql.params.substitution]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor-test-util :as sql.qp-test-util]
   [metabase.driver.util :as driver.u]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.test-metadata :as meta]
   [metabase.lib.test-util :as lib.tu]
   [metabase.lib.test-util.notebook-helpers :as notebook-helpers]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.compile :as qp.compile]
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.query-processor.test :as qp]
   [metabase.secrets.core :as secret]
   [metabase.secrets.models.secret :as models.secret]
   [metabase.sync.core :as sync]
   [metabase.sync.fetch-metadata :as fetch-metadata]
   [metabase.sync.util :as sync-util]
   [metabase.system.core :as system]
   [metabase.test :as mt]
   [metabase.test.data.dataset-definitions :as defs]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.impl.get-or-create :as test.get-or-create]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.snowflake :as test.data.snowflake]
   [metabase.test.data.sql :as sql.tx]
   [metabase.test.data.sql.ddl :as ddl]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.log.capture :as log.capture]
   [metabase.util.random :as u.random]
   [metabase.warehouse-schema.models.field-user-settings :as field-user-settings]
   [metabase.warehouses.core :as warehouses]
   [metabase.warehouses.models.database :as database]
   [ring.util.codec :as codec]
   [toucan2.core :as t2])
  (:import
   (java.io StringWriter)
   (java.security KeyFactory)
   (java.security.spec PKCS8EncodedKeySpec)
   (net.snowflake.client.internal.jdbc SnowflakeConnectString)
   (org.bouncycastle.openssl PKCS8Generator)
   (org.bouncycastle.openssl.jcajce JcaPEMWriter JcaPKCS8Generator JceOpenSSLPKCS8EncryptorBuilder)))

(set! *warn-on-reflection* true)

(deftest ^:parallel default-schema-test
  (mt/test-driver :snowflake
    (testing "details naming no schema fall back to PUBLIC, which is how Metabase has always read them"
      (is (= "PUBLIC"
             (driver.sql/default-schema :snowflake (lib.metadata/database (mt/metadata-provider))))))
    (testing "schema configured in the JDBC additional options"
      (let [details (assoc (:details (mt/db)) :additional-options "schema=INFORMATION_SCHEMA")]
        (mt/with-temp [:model/Database database {:engine :snowflake, :details details}]
          (is (= "INFORMATION_SCHEMA"
                 (driver.sql/default-schema :snowflake (driver.u/ensure-lib-database database)))))))))

(deftest ^:parallel connection-hosts-test
  (are [details expected] (= expected (driver/connection-hosts :snowflake details))
    {:account "xy12345.us-east-2.aws"}
    ["xy12345.us-east-2.aws.snowflakecomputing.com"]

    {:account "xy12345" :use-hostname true :host "snowflake.example.com"}
    ["snowflake.example.com"]

    {:account "xy12345" :use-hostname true :host "https://snowflake.example.com:443"}
    ["snowflake.example.com"]))

(defn- query->native! [query]
  (let [check-sql-fn (fn [_ _ sql & _]
                       (throw (ex-info "done" {::native-query sql})))]
    (with-redefs [sql-jdbc.execute/prepared-statement check-sql-fn
                  sql-jdbc.execute/execute-statement! check-sql-fn]
      (try
        (qp/process-query query)
        (is false "no statement created")
        (catch Exception e
          (-> e u/all-ex-data ::native-query))))))

(use-fixtures :each (fn [thunk]
                      ;; 1. If sync fails when loading a test dataset, don't swallow the error; throw an Exception so we
                      ;;    can debug it. This is much less confusing when trying to fix broken tests.
                      ;;
                      ;; 2. Make sure we're in Honey SQL 2 mode for all the little SQL snippets we're compiling in these
                      ;;    tests.
                      (binding [sync-util/*log-exceptions-and-continue?* false]
                        (thunk))))

(deftest ^:synchronized sanity-check-test
  (mt/test-driver
    :snowflake
    (mt/dataset
      attempted-murders
      (is (= [20]
             (mt/first-row
              (mt/run-mbql-query attempts
                {:aggregation [[:count]]})))))))

(deftest ^:synchronized describe-fields-test
  (mt/test-driver
    :snowflake
    (is (=? [{:name "id"
              :database-type "NUMBER"
              :database-required false
              :database-is-auto-increment true
              :base-type :type/BigInteger
              :json-unfolding false
              :database-position 0
              :pk? true}
             {:name "name"
              :database-type "VARCHAR"
              :database-required false
              :database-is-auto-increment false
              :base-type :type/Text
              :json-unfolding false
              :database-position 1}
             {:name "category_id"
              :database-type "NUMBER"
              :database-required false
              :database-is-auto-increment false
              :base-type :type/BigInteger
              :json-unfolding false
              :database-position 2}
             {:name "latitude"
              :database-type "DOUBLE"
              :database-required false
              :database-is-auto-increment false
              :base-type :type/Float
              :json-unfolding false
              :database-position 3}
             {:name "longitude"
              :database-type "DOUBLE"
              :database-required false
              :database-is-auto-increment false
              :base-type :type/Float
              :json-unfolding false
              :database-position 4}
             {:name "price"
              :database-type "NUMBER"
              :database-required false
              :database-is-auto-increment false
              :base-type :type/BigInteger
              :json-unfolding false
              :database-position 5}]
            (sort-by :database-position
                     (into [] (fetch-metadata/fields-metadata (lib.metadata/database (mt/metadata-provider)) {:table-names ["venues"]})))))))

(deftest ^:parallel quote-name-test
  (is (nil? (#'driver.snowflake/quote-name nil)))
  (is (= "\"alma\"" (#'driver.snowflake/quote-name "alma")))
  (is (= "\"Al\"\"aba\"\"Ma\"" (#'driver.snowflake/quote-name "Al\"aba\"Ma"))))

(defn- put-get-as-the-client-reads-it
  "The `enablePutGet` value the Snowflake client resolves `spec` to, asking its own parser. `clojure.java.jdbc` hands
  it the URL built from `:subname` and every other spec key as a connection property."
  [spec]
  (let [url   (str "jdbc:" (:subprotocol spec) ":" (:subname spec))
        props (java.util.Properties.)]
    (doseq [[k v] (dissoc spec :classname :subprotocol :subname)
            :when (some? v)]
      (.setProperty props (name k) (str v)))
    (get (.getParameters (SnowflakeConnectString/parse url props)) "ENABLEPUTGET")))

(deftest ^:parallel connection-details->spec-test
  (let [details {:role nil
                 :warehouse "COMPUTE_WH"
                 :additional-options nil
                 :db "v3_sample-dataset"
                 :password "passwd"
                 :let-user-control-scheduling false
                 :private-key-options "uploaded"
                 :private-key-source nil
                 :port nil
                 :advanced-options true
                 :private-key-id 1
                 :schema-filters-type "all"
                 :account "ls10467.us-east-2.aws"
                 :private-key-value nil
                 :tunnel-enabled false
                 :engine :snowflake
                 :private-key-creator-id 3
                 :user "SNOWFLAKE_DEVELOPER"
                 :private-key-created-at "2024-01-05T19:10:30.861839Z"
                 :host ""}]
    (testing "Database name is always quoted in jdbc spec"
      (is (=? "\"v3_sample-dataset\""
              (:db (sql-jdbc.conn/connection-details->spec :snowflake details)))))
    (testing "Subname is replaced if hostname is provided (#22133)"
      (are [use-hostname alternative-host expected-subname] (=? expected-subname
                                                                (:subname (let [details (-> details
                                                                                            (assoc :host alternative-host)
                                                                                            (assoc :use-hostname use-hostname))]
                                                                            (sql-jdbc.conn/connection-details->spec :snowflake details))))
        true nil "//ls10467.us-east-2.aws.snowflakecomputing.com/"
        true "" "//ls10467.us-east-2.aws.snowflakecomputing.com/"
        true "  " "//ls10467.us-east-2.aws.snowflakecomputing.com/"
        true "snowflake.example.com/" "//snowflake.example.com/"
        true "snowflake.example.com" "//snowflake.example.com/"
        false nil "//ls10467.us-east-2.aws.snowflakecomputing.com/"
        false "" "//ls10467.us-east-2.aws.snowflakecomputing.com/"
        false "snowflake.example.com/" "//ls10467.us-east-2.aws.snowflakecomputing.com/"
        false "snowflake.example.com" "//ls10467.us-east-2.aws.snowflakecomputing.com/"))
    (testing "Unsafe options are removed"
      (doseq [opts [nil "enablePutGet=true"]]
        (let [spec (sql-jdbc.conn/connection-details->spec :snowflake (assoc details :additional-options opts))]
          (is (= "false" (:enablePutGet spec)))
          (is (not (re-find #"(?i)enablePutGet" (str (:subname spec))))))))
    (testing "...including through a detail key in another casing, which the client would read in place of ours"
      (doseq [k ["Enableputget" "eNableputget" "ENablePutGet" "enableputget" "ENABLEPUTGET" " enablePutGet "]]
        (testing (pr-str k)
          (is (= "false" (put-get-as-the-client-reads-it
                          (sql-jdbc.conn/connection-details->spec :snowflake (assoc details (keyword k) "true"))))))))
    (testing "additional options wins over top-level schema"
      ;; https://github.com/metabase/metabase/issues/65493
      (let [details (assoc details :schema "BAD" :additional-options "schema=GOOD")
            spec (sql-jdbc.conn/connection-details->spec :snowflake details)]
        (is (nil? (:schema spec)))
        (is (re-find #"schema=GOOD" (:subname spec)))))
    (testing "Application parameter is set to identify Metabase connections"
      (is (= "Metabase_Metabase"
             (:application (sql-jdbc.conn/connection-details->spec :snowflake details)))))))

(def ^:private wif-base-details
  {:account "acct.us-east-2.aws"
   :warehouse "COMPUTE_WH"
   :db "TESTDB"
   :user "SERVICE_USER"
   :auth-mode "wif"})

(deftest ^:parallel connection-details->spec-wif-oidc-inline-test
  (testing "WIF OIDC with an inline pasted JWT sets :token"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc wif-base-details
                       :wif-provider "OIDC"
                       :wif-token "eyJhbGciOi.the-jwt.signature"))]
      (is (= "WORKLOAD_IDENTITY" (:authenticator spec)))
      (is (= "OIDC" (:workloadIdentityProvider spec)))
      (is (= "eyJhbGciOi.the-jwt.signature" (:token spec)))
      (is (not (contains? spec :token_file_path))))))

(deftest ^:synchronized connection-details->spec-wif-oidc-file-path-test
  (testing "WIF OIDC with a token file path slurps the file into :token (Snowflake JDBC ignores token_file_path outside auto mode)"
    (mt/with-temp-file [tok-path "wif-token"]
      (spit tok-path "eyJhbGciOi.file-jwt.signature\n")
      (let [spec (sql-jdbc.conn/connection-details->spec
                  :snowflake
                  (assoc wif-base-details
                         :wif-provider        "OIDC"
                         :wif-token-file-path tok-path))]
        (is (= "eyJhbGciOi.file-jwt.signature" (:token spec)) "trailing newline stripped")
        (is (not (contains? spec :token_file_path)))))))

(deftest connection-details->spec-wif-oidc-file-path-wins-test
  (testing "file path wins over inline token"
    (mt/with-temp-file [tok-path "wif-token"]
      (spit tok-path "from-file")
      (mt/with-temp-env-var-value! [mb-readable-paths (.getParent (java.io.File. ^String tok-path))]
        (let [spec (sql-jdbc.conn/connection-details->spec
                    :snowflake
                    (assoc wif-base-details
                           :wif-provider        "OIDC"
                           :wif-token           "from-inline"
                           :wif-token-file-path tok-path))]
          (is (= "from-file" (:token spec))))))))

(deftest ^:synchronized connection-details->spec-wif-oidc-file-path-readable-paths-test
  (testing "the token file is read only from a directory `readable-paths` allows"
    (mt/with-temp-file [tok-path "wif-token"]
      (spit tok-path "from-file")
      (let [spec (fn [] (sql-jdbc.conn/connection-details->spec
                         :snowflake
                         (assoc wif-base-details
                                :wif-provider        "OIDC"
                                :wif-token-file-path tok-path)))]
        (mt/with-temp-env-var-value! [mb-readable-paths "NONE"]
          (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Reading from path is disallowed" (spec))))
        (mt/with-temp-env-var-value! [mb-readable-paths (.getParent (java.io.File. ^String tok-path))]
          (is (= "from-file" (:token (spec)))))))))

(defn- fake-jwt
  "Build a JWT-shaped string with `claims` as the payload. Header and signature are placeholders —
  the token is only parseable, not verifiable."
  [claims]
  (let [encoder (java.util.Base64/getUrlEncoder)
        encode  (fn [m] (String. (.encode encoder (.getBytes (json/encode m) "UTF-8")) "UTF-8"))]
    (str (encode {:alg "none"}) "." (encode claims) ".sig")))

(deftest ^:parallel connection-details->spec-wif-sets-expiry-from-jwt-test
  (testing "when the OIDC token carries `exp`, spec gets :password-expiry-timestamp for pool auto-invalidation"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc wif-base-details
                       :wif-provider "OIDC"
                       :wif-token    (fake-jwt {:exp 1700000000 :sub "s"})))]
      (is (= 1700000000000 (:password-expiry-timestamp spec)))))
  (testing "no exp claim → no :password-expiry-timestamp on the spec"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc wif-base-details
                       :wif-provider "OIDC"
                       :wif-token    (fake-jwt {:sub "s"})))]
      (is (not (contains? spec :password-expiry-timestamp))))))

(deftest ^:parallel connection-details->spec-wif-cloud-providers-test
  (testing "WIF AWS/AZURE/GCP set no client-side credential fields (self-hosted only -- Metabase Cloud rejects these)"
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
      (doseq [provider ["AWS" "AZURE" "GCP"]]
        (testing provider
          (let [spec (sql-jdbc.conn/connection-details->spec
                      :snowflake
                      (assoc wif-base-details :wif-provider provider))]
            (is (= "WORKLOAD_IDENTITY" (:authenticator spec)))
            (is (= provider (:workloadIdentityProvider spec)))
            (is (not (contains? spec :token)))
            (is (not (contains? spec :token_file_path)))))))))

(deftest ^:parallel connection-details->spec-wif-hosted-rejects-ambient-providers-test
  (testing "On Metabase Cloud, ambnient WIF providers (e.g., AWS, AZURE, GCP) are not allowed."
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (doseq [provider ["AWS" "AZURE" "GCP"]]
        (testing provider
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"not available on Metabase Cloud"
               (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc wif-base-details :wif-provider provider))))))))
  (testing "WIF OIDC with an explicit token is still allowed on Metabase Cloud."
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (let [spec (sql-jdbc.conn/connection-details->spec
                  :snowflake
                  (assoc wif-base-details :wif-provider "OIDC" :wif-token "eyJhbGciOi.jwt.sig"))]
        (is (= "WORKLOAD_IDENTITY" (:authenticator spec)))
        (is (= "OIDC" (:workloadIdentityProvider spec)))
        (is (= "eyJhbGciOi.jwt.sig" (:token spec))))))
  (testing (str "A missing wif-provider on Metabase Cloud is rejected too to prevent the Snowflake JDBC driver "
                "from using ambient providers.")
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly true)]
      (doseq [[label details] [["nil"   (dissoc wif-base-details :wif-provider)]
                               ["blank" (assoc wif-base-details :wif-provider "")]]]
        (testing label
          (is (thrown-with-msg?
               clojure.lang.ExceptionInfo
               #"required on Metabase Cloud"
               (sql-jdbc.conn/connection-details->spec :snowflake details)))))))
  (testing "Off Metabase Cloud, ambient WIF providers continue to work."
    (mt/with-dynamic-fn-redefs [premium-features/is-hosted? (constantly false)]
      (doseq [provider ["AWS" "AZURE" "GCP"]]
        (testing provider
          (let [spec (sql-jdbc.conn/connection-details->spec
                      :snowflake
                      (assoc wif-base-details :wif-provider provider))]
            (is (= "WORKLOAD_IDENTITY" (:authenticator spec)))
            (is (= provider (:workloadIdentityProvider spec)))))))))

(deftest ^:parallel wif-provider-options-hidden-when-hosted-test
  (let [wif-provider-values
        (fn [] (->> (:details-fields (:snowflake (driver.u/available-drivers-info)))
                    (m/find-first #(= "wif-provider" (:name %)))
                    :options
                    (mapv :value)))]
    (testing "On Metabase Cloud, the ambient options are stripped from the wif-provider select."
      (mt/with-premium-features #{:hosting}
        (is (= ["OIDC"] (wif-provider-values)))))
    (testing "Off Metabase Cloud, every provider is offered."
      (mt/with-premium-features #{}
        (is (= ["OIDC" "AWS" "AZURE" "GCP"] (wif-provider-values)))))))

(deftest ^:parallel connection-details->spec-wif-strips-legacy-creds-test
  (testing "under WIF, stray password and private-key fields do not leak into the JDBC spec"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc wif-base-details
                       :wif-provider "OIDC"
                       :wif-token "jwt"
                       :password "stale-password"
                       :private-key-value "stale-key"
                       :private-key-options "uploaded"))]
      (is (not (contains? spec :password)))
      (is (not (contains? spec :private_key_file)))
      (is (nil? (:connection-uri spec))))))

(def ^:private oauth-cc-base-details
  {:account                 "acct.us-east-2.aws"
   :warehouse               "COMPUTE_WH"
   :db                      "TESTDB"
   :user                    "SERVICE_USER"
   :auth-mode               "oauth-client-credentials"
   :oauth-client-id         "metabase-client"
   :oauth-client-secret     "shh"
   :oauth-token-request-url "https://idp.example.com/oauth2/v1/token"})

(deftest ^:parallel connection-details->spec-oauth-client-credentials-test
  (testing "oauth-client-credentials emits the Snowflake JDBC OAuth properties"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc oauth-cc-base-details :oauth-scope "session:role:ANALYST"))]
      (is (= "oauth_client_credentials" (:authenticator spec)))
      (is (= "metabase-client" (:oauthClientId spec)))
      (is (= "shh" (:oauthClientSecret spec)))
      (is (= "https://idp.example.com/oauth2/v1/token" (:oauthTokenRequestUrl spec)))
      (is (= "session:role:ANALYST" (:oauthScope spec))))))

(deftest ^:parallel connection-details->spec-oauth-client-credentials-scope-optional-test
  (testing "omitting oauth-scope leaves :oauthScope absent"
    (let [spec (sql-jdbc.conn/connection-details->spec :snowflake oauth-cc-base-details)]
      (is (= "oauth_client_credentials" (:authenticator spec)))
      (is (not (contains? spec :oauthScope)))))
  (testing "a blank oauth-scope is treated as absent"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc oauth-cc-base-details :oauth-scope "   "))]
      (is (not (contains? spec :oauthScope))))))

(deftest ^:parallel connection-details->spec-oauth-client-credentials-strips-legacy-creds-test
  (testing "under oauth-client-credentials, stale password / private-key / wif fields do not leak"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc oauth-cc-base-details
                       :password            "stale-password"
                       :private-key-value   "stale-key"
                       :private-key-options "uploaded"
                       :wif-provider        "OIDC"
                       :wif-token           "stale-jwt"))]
      (is (= "oauth_client_credentials" (:authenticator spec)))
      (is (not (contains? spec :password)))
      (is (not (contains? spec :private_key_file)))
      (is (not (contains? spec :token)))
      (is (not (contains? spec :workloadIdentityProvider)))
      (is (nil? (:connection-uri spec)))))
  (testing "Metabase-side oauth-* detail keys don't leak through alongside the JDBC property names"
    (let [spec (sql-jdbc.conn/connection-details->spec :snowflake oauth-cc-base-details)]
      (is (not (contains? spec :oauth-client-id)))
      (is (not (contains? spec :oauth-client-secret)))
      (is (not (contains? spec :oauth-token-request-url)))
      (is (not (contains? spec :oauth-scope))))))

(deftest ^:parallel connection-details->spec-explicit-auth-mode-test
  (testing "an explicit :auth-mode wins over stale credentials of the previous method"
    (let [details {:account             "acct.us-east-2.aws"
                   :warehouse           "COMPUTE_WH"
                   :db                  "TESTDB"
                   :user                "SERVICE_USER"
                   :password            "passwd"
                   :private-key-options "uploaded"
                   :private-key-value   (mt/bytes->base64-data-uri (u/string-to-bytes "pk"))}]
      (testing "key-pair"
        (let [spec (sql-jdbc.conn/connection-details->spec
                    :snowflake
                    (assoc details :auth-mode "key-pair" :use-password true))]
          (is (not (contains? spec :password)))
          (is (some? (:private_key_file spec)))))
      (testing "password"
        (let [spec (sql-jdbc.conn/connection-details->spec
                    :snowflake
                    (assoc details :auth-mode "password" :use-password false))]
          (is (= "passwd" (:password spec)))
          (is (not (contains? spec :private_key_file))))))))

(deftest ^:parallel connection-details->spec-wif-role-as-property-test
  (testing "under WIF, :role is in the JDBC properties map"
    (let [spec (sql-jdbc.conn/connection-details->spec
                :snowflake
                (assoc wif-base-details
                       :role "MY_ROLE"
                       :wif-provider "OIDC"
                       :wif-token "jwt"))]
      (is (= "MY_ROLE" (:role spec)))
      (is (nil? (:connection-uri spec))))))

(deftest ^:parallel normalize-details-auth-mode-backfill-test
  (testing ":auth-mode is backfilled when auth-related keys imply a mode"
    (are [in expected] (= expected (:auth-mode (#'driver.snowflake/normalize-details in)))
      {:password "abc"}                          "password"
      {:private-key-path  "/tmp/k"}              "key-pair"
      {:private-key-value "xxx"}                 "key-pair"
      {:private-key-id    1}                     "key-pair"
      {:password "abc" :private-key-path "/x"}   "key-pair"))
  (testing "no auth signals leaves :auth-mode absent (matters for overlay maps)"
    (is (not (contains? (#'driver.snowflake/normalize-details {}) :auth-mode)))
    (is (not (contains? (#'driver.snowflake/normalize-details {:account "acct"}) :auth-mode))))
  (testing "an explicit :auth-mode is preserved"
    (are [in] (= (:auth-mode in) (:auth-mode (#'driver.snowflake/normalize-details in)))
      {:auth-mode "wif"      :wif-token "jwt"}
      {:auth-mode "password" :password  "abc"}
      {:auth-mode "key-pair" :private-key-value "xxx"})))

(deftest ^:parallel normalize-details-use-password-follows-auth-mode-test
  (testing ":use-password follows an explicit :auth-mode"
    (are [in expected] (= expected (:use-password (#'driver.snowflake/normalize-details in)))
      {:auth-mode "key-pair" :use-password true  :password "abc" :private-key-id 1} false
      {:auth-mode "key-pair" :password "abc"}                                       false
      {:auth-mode "password" :use-password false :password "abc" :private-key-id 1} true
      {:auth-mode "password" :password "abc" :private-key-id 1}                     true))
  (testing "the selected method is tried first when the details are migrated"
    (are [in expected] (= expected (-> (driver/db-details-to-test-and-migrate
                                        :snowflake
                                        (#'driver.snowflake/normalize-details in))
                                       first meta :auth))
      {:auth-mode "key-pair" :use-password true  :password "abc" :private-key-id 1} :private-key-id
      {:auth-mode "password" :use-password false :password "abc" :private-key-id 1} :password)))

(deftest ^:parallel db-details-to-test-and-migrate-oauth-client-credentials-test
  (testing "oauth-client-credentials-only details are unambiguous — no candidates returned"
    (is (nil? (driver/db-details-to-test-and-migrate :snowflake oauth-cc-base-details))))
  (testing "when oauth-client-credentials and password are both set, oauth is tried first"
    (let [candidates (driver/db-details-to-test-and-migrate
                      :snowflake
                      (assoc oauth-cc-base-details :password "stale-pw"))]
      (is (some? candidates))
      (is (= :oauth-client-credentials (-> candidates first meta :auth))))))

(deftest ^:parallel db-details-to-test-and-migrate-wif-test
  (testing "WIF-only details are unambiguous — no candidates returned"
    (is (nil? (driver/db-details-to-test-and-migrate
               :snowflake
               (assoc wif-base-details
                      :wif-provider "OIDC"
                      :wif-token    "jwt")))))
  (testing "when WIF and password are both set, WIF is tried first"
    (let [candidates (driver/db-details-to-test-and-migrate
                      :snowflake
                      (assoc wif-base-details
                             :password     "stale-pw"
                             :wif-provider "OIDC"
                             :wif-token    "jwt"))]
      (is (some? candidates))
      (is (= :wif (-> candidates first meta :auth))))))

(defn- mint-github-actions-oidc-token
  "Returns a JWT for `audience` from the GitHub Actions OIDC endpoint, or nil when not running
  under a GH Actions job with `id-token: write`."
  [audience]
  (let [req-token (System/getenv "ACTIONS_ID_TOKEN_REQUEST_TOKEN")
        req-url   (System/getenv "ACTIONS_ID_TOKEN_REQUEST_URL")]
    (when (and (not (str/blank? req-token)) (not (str/blank? req-url)))
      (let [{:keys [status body]} (http/get (str req-url "&audience=" audience)
                                            {:headers          {"Authorization" (str "Bearer " req-token)}
                                             :throw-exceptions false})]
        (when (= 200 status)
          (:value (json/decode+kw body)))))))

(defn- wif-user-or-skip
  "Returns the WIF service username, or nil to signal the test should skip. Refuses to silently
  skip: if MB_SNOWFLAKE_TEST_WIF_USER isn't set, records a test failure with instructions instead
  of leaving the test as a no-op. Set the env var to 'skip' to opt out explicitly (REPL, contexts
  without a matching Snowflake WORKLOAD_IDENTITY subject)."
  []
  (let [wif-user (tx/db-test-env-var :snowflake :wif-user)]
    (cond
      (= "skip" wif-user) nil
      (str/blank? wif-user) (do (is false
                                    (str "MB_SNOWFLAKE_TEST_WIF_USER isn't set. Set it to the "
                                         "Snowflake WIF service user (e.g. 'METABASE WIF'), or "
                                         "to 'skip' to opt out."))
                                nil)
      :else wif-user)))

(defn- wif-live-details-with-token
  "WIF details map for the live tests, `token-source` merged in (`:wif-token` or `:wif-token-file-path`)."
  [token-source]
  (merge {:account      (tx/db-test-env-var-or-throw :snowflake :wif-account)
          :user         (tx/db-test-env-var-or-throw :snowflake :wif-user)
          :warehouse    (tx/db-test-env-var-or-throw :snowflake :wif-warehouse)
          :db           (tx/db-test-env-var-or-throw :snowflake :wif-db)
          :role         (tx/db-test-env-var :snowflake :wif-role)
          :auth-mode    "wif"
          :wif-provider "OIDC"}
         token-source))

(deftest ^:synchronized snowflake-wif-live-test
  ;; End-to-end test against a real Snowflake WIF-configured service user.
  ;;
  ;; In CI (GH Actions Snowflake Driver Tests job) we mint a fresh OIDC token on-demand — GH's
  ;; tokens live 15 minutes and the full snowflake suite runs > 30 minutes, so a token minted at
  ;; job start would be expired before this test fires. Locally, if
  ;; MB_SNOWFLAKE_TEST_WIF_TOKEN_FILE points to a JWT on disk, we use that as a fallback.
  (mt/test-driver
    :snowflake
    (when-let [wif-user (wif-user-or-skip)]
      (when-let [token (or (mint-github-actions-oidc-token "snowflakecomputing.com")
                           (some-> (tx/db-test-env-var :snowflake :wif-token-file)
                                   slurp
                                   str/trim))]
        (let [details (wif-live-details-with-token {:wif-token token})]
          (testing "can-connect? via WIF"
            (is (true? (driver/can-connect? :snowflake details))))
          (testing "session identifies as the WIF service user (proves auth flowed through WIF, not a fallback)"
            (let [spec (sql-jdbc.conn/connection-details->spec :snowflake details)
                  rows (jdbc/query spec ["SELECT CURRENT_USER() AS \"user\""])]
              (is (= [{:user wif-user}] rows)))))))))

(deftest ^:synchronized snowflake-wif-live-rotation-test
  ;; Proves the exp-driven pool rotation path works end-to-end: pool built with token A, we backdate the
  ;; cached :password-expiry-timestamp to simulate expiry, rotate the file to token B, then a follow-up query rebuilds
  ;; the pool with the fresh token. Requires the GH Actions OIDC env vars.
  (mt/test-driver
    :snowflake
    (when-let [wif-user (wif-user-or-skip)]
      (when-let [token-a (mint-github-actions-oidc-token "snowflakecomputing.com")]
        (mt/with-temp-file [tok-file "wif-tok"]
          (spit tok-file token-a)
          (mt/with-temp [:model/Database db {:engine  :snowflake
                                             :details (wif-live-details-with-token {:wif-token-file-path tok-file})}]
            (let [pool-cache #'sql-jdbc.conn/pool-cache-key->connection-pool
                  cache-key  [(:id db) :default]
                  query!     (fn []
                               (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/ensure-lib-database db))
                                           ["SELECT CURRENT_USER() AS \"user\""]))]
              (testing "initial query works with token-a"
                (is (= [{:user wif-user}] (query!))))
              (let [initial-exp (get-in (pool-cache) [cache-key :password-expiry-timestamp])]
                (is (integer? initial-exp)
                    ":password-expiry-timestamp propagated from resolve-wif-credentials to the pool spec")
                (is (< (u/now-epoch-ms) initial-exp)
                    "initial expiry is in the future — pool wouldn't be invalidated yet")
                (testing "after simulating expiry + rotating file, next query rebuilds the pool with the new token"
                  ;; Sleep 1.1s so the fresh mint gets a strictly-later `exp` (GH exp is second-precision).
                  (Thread/sleep 1100)
                  (let [token-b (mint-github-actions-oidc-token "snowflakecomputing.com")]
                    (is (not= token-a token-b) "second mint returns a distinct token")
                    (spit tok-file token-b)
                    ;; Backdate the cached expiry — this is what token expiry looks like to `pool-invalidation-reason`.
                    (#'sql-jdbc.conn/swap-pools-state! assoc-in [:pools cache-key :password-expiry-timestamp] 1)
                    (is (= [{:user wif-user}] (query!))
                        "query succeeds after simulated expiry — pool must have been rebuilt with token-b")
                    (let [new-exp (get-in (pool-cache) [cache-key :password-expiry-timestamp])]
                      (is (> new-exp initial-exp)
                          "new pool's :password-expiry-timestamp reflects the fresher token"))))))))))))

(defn- oauth-cc-user-or-skip
  "Returns the Snowflake service username for the OAuth client-credentials live test, or nil to
  signal skip. If MB_SNOWFLAKE_TEST_OAUTH_CC_USER isn't set, records a test failure with
  instructions. Set the env var to 'skip' to opt out explicitly (REPL, forks, release branches)."
  []
  (let [u (tx/db-test-env-var :snowflake :oauth-cc-user)]
    (cond
      (= "skip" u)   nil
      (str/blank? u) (do (is false
                             (str "MB_SNOWFLAKE_TEST_OAUTH_CC_USER isn't set. Set it to the "
                                  "Snowflake OAuth service user (TYPE=SERVICE), or to 'skip' to "
                                  "opt out."))
                         nil)
      :else          u)))

(defn- oauth-cc-live-details
  "Details map for the OAuth client-credentials live test. `:role` and `:oauth-scope` are added
  only when their env vars are set."
  [user]
  (let [role  (tx/db-test-env-var :snowflake :oauth-cc-role)
        scope (tx/db-test-env-var :snowflake :oauth-cc-scope)]
    (cond-> {:account                 (tx/db-test-env-var-or-throw :snowflake :oauth-cc-account)
             :user                    user
             :warehouse               (tx/db-test-env-var-or-throw :snowflake :oauth-cc-warehouse)
             :db                      (tx/db-test-env-var-or-throw :snowflake :oauth-cc-db)
             :auth-mode               "oauth-client-credentials"
             :oauth-client-id         (tx/db-test-env-var-or-throw :snowflake :oauth-cc-client-id)
             :oauth-client-secret     (tx/db-test-env-var-or-throw :snowflake :oauth-cc-client-secret)
             :oauth-token-request-url (tx/db-test-env-var-or-throw :snowflake :oauth-cc-token-request-url)}
      role  (assoc :role role)
      scope (assoc :oauth-scope scope))))

(deftest ^:synchronized snowflake-oauth-client-credentials-live-test
  ;; End-to-end test against a real Snowflake user via an External OAuth integration whose IdP
  ;; (e.g. AWS Cognito) honors the OAuth 2.0 client-credentials grant. The Snowflake JDBC driver
  ;; itself calls the IdP's token endpoint with `oauth-client-id` + `oauth-client-secret`,
  ;; receives a JWT, and submits it to Snowflake per new connection.
  (mt/test-driver
    :snowflake
    (when-let [user (oauth-cc-user-or-skip)]
      (let [details (oauth-cc-live-details user)]
        (testing "can-connect? via OAuth client-credentials"
          (is (true? (driver/can-connect? :snowflake details))))
        (testing "session identifies as the OAuth service user (proves auth flowed through OAuth)"
          (let [spec (sql-jdbc.conn/connection-details->spec :snowflake details)
                rows (jdbc/query spec ["SELECT CURRENT_USER() AS \"user\""])]
            (is (= [{:user user}] rows))))))))

(defn- pem->private-key
  [pem]
  (let [encoded (-> pem
                    (str/replace #"-----(?:BEGIN|END) (?:\p{Alnum}+ )?PRIVATE KEY-----" "")
                    (str/replace #"\s" "")
                    u/decode-base64-to-bytes
                    (PKCS8EncodedKeySpec.))]
    (.generatePrivate (KeyFactory/getInstance "RSA") encoded)))

(defn- encrypt-pkcs8-pem
  [private-key ^String passphrase]
  (let [encryptor (-> (JceOpenSSLPKCS8EncryptorBuilder. PKCS8Generator/AES_256_CBC)
                      (.setPassword (.toCharArray passphrase))
                      (.build))
        sw (StringWriter.)]
    (with-open [pw (JcaPEMWriter. sw)]
      (.writeObject pw (JcaPKCS8Generator. private-key encryptor)))
    (str sw)))

(deftest ^:parallel private-key-passphrase-test
  (mt/test-driver :snowflake
    (let [raw-pem (tx/db-test-env-var-or-throw :snowflake :private-key)
          private-key (pem->private-key raw-pem)]
      (are [passphrase] (driver/can-connect? :snowflake (-> (:details (mt/db))
                                                            (dissoc :private-key-id)  ; make sure the stored secret doesn't shadow our new value
                                                            (assoc :private-key-value      (mt/priv-key->base64-uri (encrypt-pkcs8-pem private-key passphrase))
                                                                   :private-key-options    "uploaded"
                                                                   :private-key-passphrase passphrase)))
        "passphrase"
        "space and numb3r5"
        "special,./;'[]-=`~!@#$%^&*()_+|}{:?><}chars"
        "üñïçodé"))))

(deftest sensitive-detail-values-key-pair-passphrase-test
  (testing (str "the key-pair passphrase of a stored Database is a sensitive detail value, and the connect string of "
                "the driver, which the driver quotes when the string does not parse, holds it form-encoded. The doctor "
                "redacts the sensitive detail values in each form, see metabase-enterprise.metabot.doctor.redact-test")
    (let [passphrase "my key pass&1"
          details    {:account                "acct.us-east-2.aws"
                      :user                   "SVC"
                      :db                     "ANALYTICS"
                      :auth-mode              "key-pair"
                      :use-password           false
                      :private-key-options    "uploaded"
                      :private-key-value      (mt/priv-key->base64-uri
                                               "-----BEGIN PRIVATE KEY-----\nMIIEvQIBADANBg\n-----END PRIVATE KEY-----")
                      :private-key-passphrase passphrase}]
      (mt/with-temp [:model/Database _ {:engine :snowflake :details details}]
        (let [url (some #(when (and (string? %) (str/includes? % "private_key_pwd=")) %)
                        (vals (sql-jdbc.conn/connection-details->spec :snowflake details)))]
          (is (contains? (set (warehouses/sensitive-detail-values)) passphrase))
          (is (str/includes? url (str "private_key_pwd=" (codec/form-encode passphrase)))))))))

(deftest ^:parallel ddl-statements-test
  (testing "make sure we didn't break the code that is used to generate DDL statements when we add new test datasets"
    (mt/with-dynamic-fn-redefs [test.data.snowflake/qualified-db-name (constantly "v4_test-data")]
      (testing "Create DB DDL statements"
        (is (= "DROP DATABASE IF EXISTS \"v4_test-data\"; CREATE DATABASE \"v4_test-data\";"
               (sql.tx/create-db-sql :snowflake (mt/get-dataset-definition defs/test-data)))))
      (testing "Create Table DDL statements"
        (is (= (map
                #(str/replace % #"\s+" " ")
                ["DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"users\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"users\" (\"id\" INTEGER AUTOINCREMENT, \"name\" TEXT,
                \"last_login\" TIMESTAMP_NTZ, \"password\" TEXT, PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"categories\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"categories\" (\"id\" INTEGER AUTOINCREMENT, \"name\" TEXT NOT NULL,
                PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"venues\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"venues\" (\"id\" INTEGER AUTOINCREMENT, \"name\" TEXT,
                \"category_id\" INTEGER, \"latitude\" FLOAT, \"longitude\" FLOAT, \"price\" INTEGER, PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"checkins\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"checkins\" (\"id\" INTEGER AUTOINCREMENT, \"date\" DATE,
                \"user_id\" INTEGER, \"venue_id\" INTEGER, PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"products\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"products\" (\"id\" INTEGER AUTOINCREMENT, \"ean\" TEXT,
                \"title\" TEXT, \"category\" TEXT, \"vendor\" TEXT, \"price\" FLOAT, \"rating\" FLOAT, \"created_at\"
                TIMESTAMP_TZ, PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"people\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"people\" (\"id\" INTEGER AUTOINCREMENT, \"address\" TEXT,
                \"email\" TEXT, \"password\" TEXT, \"name\" TEXT, \"city\" TEXT, \"longitude\" FLOAT, \"state\" TEXT,
                \"source\" TEXT, \"birth_date\" DATE, \"zip\" TEXT, \"latitude\" FLOAT, \"created_at\" TIMESTAMP_TZ,
                PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"reviews\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"reviews\" (\"id\" INTEGER AUTOINCREMENT, \"product_id\" INTEGER,
                \"reviewer\" TEXT, \"rating\" INTEGER, \"body\" TEXT, \"created_at\" TIMESTAMP_TZ, PRIMARY KEY (\"id\")) ;"
                 "DROP TABLE IF EXISTS \"v4_test-data\".\"PUBLIC\".\"orders\";"
                 "CREATE TABLE \"v4_test-data\".\"PUBLIC\".\"orders\" (\"id\" INTEGER AUTOINCREMENT, \"user_id\" INTEGER,
                \"product_id\" INTEGER, \"subtotal\" FLOAT, \"tax\" FLOAT, \"total\" FLOAT, \"discount\" FLOAT, \"created_at\"
                TIMESTAMP_TZ, \"quantity\" INTEGER, PRIMARY KEY (\"id\")) ;"
                 "ALTER TABLE \"v4_test-data\".\"PUBLIC\".\"venues\" ADD CONSTRAINT \"gory_id_categories_-1429799958\"
                FOREIGN KEY (\"category_id\") REFERENCES \"v4_test-data\".\"PUBLIC\".\"categories\" (\"id\");"
                 "ALTER TABLE \"v4_test-data\".\"PUBLIC\".\"checkins\" ADD CONSTRAINT \"kins_user_id_users_-1503129306\"
                FOREIGN KEY (\"user_id\") REFERENCES \"v4_test-data\".\"PUBLIC\".\"users\" (\"id\");"
                 "ALTER TABLE \"v4_test-data\".\"PUBLIC\".\"checkins\" ADD CONSTRAINT \"ckins_venue_id_venues_55711779\"
                FOREIGN KEY (\"venue_id\") REFERENCES \"v4_test-data\".\"PUBLIC\".\"venues\" (\"id\");"
                 "ALTER TABLE \"v4_test-data\".\"PUBLIC\".\"reviews\" ADD CONSTRAINT \"roduct_id_products_-1093665274\"
                FOREIGN KEY (\"product_id\") REFERENCES \"v4_test-data\".\"PUBLIC\".\"products\" (\"id\");"
                 "ALTER TABLE \"v4_test-data\".\"PUBLIC\".\"orders\" ADD CONSTRAINT \"ders_user_id_people_1646240302\"
                FOREIGN KEY (\"user_id\") REFERENCES \"v4_test-data\".\"PUBLIC\".\"people\" (\"id\");"
                 "ALTER TABLE \"v4_test-data\".\"PUBLIC\".\"orders\" ADD CONSTRAINT \"roduct_id_products_-1151848842\"
                FOREIGN KEY (\"product_id\") REFERENCES \"v4_test-data\".\"PUBLIC\".\"products\" (\"id\");"])
               (ddl/create-db-tables-ddl-statements :snowflake (-> (mt/get-dataset-definition defs/test-data)
                                                                   (update :database-name #(str "v4_" %))))))))))

(deftest ^:parallel simple-select-probe-query-test
  (testing "the simple-select-probe-query used by have-select-privilege? should be qualified with the Database name. Ignore blank keys."
    (mt/test-driver :snowflake
      (qp.store/with-metadata-provider (lib.tu/mock-metadata-provider
                                        {:database (assoc (lib.metadata/database (mt/metadata-provider))
                                                          :details {:db     " "
                                                                    :dbname "dbname"})})
        (is (= ["SELECT TRUE AS \"_\" FROM \"PUBLIC\".\"table\" WHERE 1 <> 1 LIMIT 0"]
               (sql-jdbc.describe-database/simple-select-probe-query :snowflake "PUBLIC" "table")))))))

(deftest ^:synchronized have-select-privilege?-test
  (mt/test-driver :snowflake
    (qp.store/with-metadata-provider (mt/id)
      (sql-jdbc.execute/do-with-connection-with-options
       :snowflake
       (mt/id)
       nil
       (fn [^java.sql.Connection conn]
         (is (sql-jdbc.sync/have-select-privilege? :snowflake conn "PUBLIC" "venues")))))))

(deftest ^:synchronized can-set-schema-in-additional-options
  (mt/test-driver :snowflake
    (qp.store/with-metadata-provider (mt/id)
      (let [schema "INFORMATION_SCHEMA"
            db-details (:details (mt/db))
            details (-> db-details
                        (assoc :additional-options (format "schema=%s" schema))
                        (dissoc :private-key-id)
                        (assoc :private-key-options "uploaded")
                        (assoc :private-key-value (mt/priv-key->base64-uri (tx/db-test-env-var-or-throw :snowflake :private-key)))
                        (assoc :use-password false))]
        (sql-jdbc.conn/with-connection-spec-for-testing-connection [spec [:snowflake details]]
          (is (= [{:s schema}] (jdbc/query spec ["select CURRENT_SCHEMA() s"])))
          (is (= 1 (count (jdbc/query spec ["select * from \"TABLES\" limit 1"])))))))))

(deftest ^:synchronized additional-options-test
  (mt/test-driver
    :snowflake
    (let [existing-details (dissoc (:details (mt/db)) :password)]
      (testing "By default no subname"
        (is (=? {:subname complement :connection-uri complement}
                (sql-jdbc.conn/connection-details->spec :snowflake existing-details))))
      (testing "add additional-options to subname"
        (is (=? {:subname #".*foo=bar.*" :connection-uri complement}
                (sql-jdbc.conn/connection-details->spec
                 :snowflake
                 (assoc existing-details :additional-options "foo=bar")))))
      (testing "role has no affect if private-key is missing"
        (is (=? {:subname #".*foo=bar.*" :connection-uri complement}
                (sql-jdbc.conn/connection-details->spec
                 :snowflake
                 (assoc existing-details
                        :role "test-role"
                        :additional-options "foo=bar")))))
      (testing "private-key-value sets connection-uri and so make sure it doesn't clobber additional-options or role"
        (is (=? {:subname #".*foo=bar.*" :connection-uri #".*foo=bar.*role=test-role"}
                (sql-jdbc.conn/connection-details->spec
                 :snowflake
                 (assoc existing-details
                        :role "test-role"
                        :private-key-value "pk"
                        :additional-options "foo=bar"))))))))

(defn- without-estimates
  "`tables`, as `describe-database` gives them, without their row count estimates."
  [tables]
  (into #{} (map #(dissoc % :estimated_row_count)) tables))

(deftest describe-database-test
  ;; This test calls driver/describe-database which queries Snowflake directly.
  ;; Requires real sync (not fake-sync) so tables actually exist in Snowflake.
  (mt/test-driver :snowflake
    (mt/dataset airports
      (tx/with-driver-supports-feature! [:snowflake :test/use-fake-sync false]
        (testing "describe-database"
          (let [expected-tables #{{:name "continent", :schema "PUBLIC", :description nil}
                                  {:name "municipality", :schema "PUBLIC", :description nil}
                                  {:name "region", :schema "PUBLIC", :description nil}
                                  {:name "country", :schema "PUBLIC", :description nil}
                                  {:name "airport", :schema "PUBLIC", :description nil}}]
            (testing "should work with normal details"
              (let [tables (:tables (driver/describe-database :snowflake (lib.metadata/database (mt/metadata-provider))))]
                (is (= expected-tables
                       (without-estimates tables)))
                (testing "with the row count estimate of each table"
                  (is (every? (comp pos-int? :estimated_row_count) tables)))))
            (testing "should accept either `:db` or `:dbname` in the details, working around a bug with the original impl"
              (is (= expected-tables
                     (without-estimates
                      (:tables (driver/describe-database :snowflake (driver.u/ensure-lib-database (update (mt/db) :details set/rename-keys {:db :dbname}))))))))
            (testing "should throw an Exception if details have neither `:db` nor `:dbname`"
              (is (thrown? Exception
                           (driver/describe-database :snowflake (driver.u/ensure-lib-database (update (mt/db) :details set/rename-keys {:db :xyz}))))))
            (testing "should use the NAME FROM DETAILS instead of the DB DISPLAY NAME to fetch metadata (#8864)"
              (is (= expected-tables
                     (without-estimates
                      (:tables (driver/describe-database :snowflake (driver.u/ensure-lib-database (assoc (mt/db) :name "ABC"))))))))))))))

(deftest ^:parallel row-count-estimates-sql-test
  (testing "One SHOW TABLES for the database, with the most rows SHOW can return, so that it does not fail above that"
    (is (= "SHOW TABLES IN DATABASE \"my \"\"db\"\"\" LIMIT 10000"
           (#'driver.snowflake/row-count-estimates-sql "my \"db\"")))))

(defn- query-row-count-estimates-with-rows
  "Calls `query-row-count-estimates` with `SHOW TABLES` giving `n` rows. Returns the options of the query and whether
  the limit was logged."
  [n]
  (let [options (atom nil)
        rows    (vec (for [i (range n)] {:schema_name "PUBLIC" :name (str "t" i) :rows 1}))]
    (log.capture/with-log-messages-for-level [messages [metabase.driver.snowflake :info]]
      (mt/with-dynamic-fn-redefs [jdbc/query (fn [_db _sql-params & [opts]] (reset! options opts) rows)]
        (#'driver.snowflake/query-row-count-estimates nil "db"))
      {:options       @options
       :limit-logged? (boolean (some #(re-find #"may have more tables than the 10000" (:message %))
                                     (messages)))})))

(deftest row-count-estimates-show-tables-limit-is-logged-test
  (testing "Fewer rows than the LIMIT log nothing"
    (is (false? (:limit-logged? (query-row-count-estimates-with-rows 9999)))))
  (testing "As many rows as the LIMIT log that later tables get no estimate"
    (is (true? (:limit-logged? (query-row-count-estimates-with-rows 10000))))))

(deftest row-count-estimates-query-has-a-time-limit-test
  (testing "The estimate query is sent with a 15 second limit"
    (is (= 15 (:timeout (:options (query-row-count-estimates-with-rows 1)))))))

(deftest ^:parallel table-row-count-estimates-feature-test
  (testing "Snowflake declares row count estimates"
    (is (true? (driver/database-supports? :snowflake :metadata/table-row-count-estimates nil)))))

(deftest describe-database-default-schema-test
  (testing "describe-database should include Tables from all schemas even if the DB has a default schema (#38135)"
    (mt/test-driver :snowflake
      (let [details     (assoc (mt/dbdef->connection-details :snowflake :db (tx/map->DatabaseDefinition {:database-name (str "Default-Schema-Test-" (u.random/random-name))}))
                               ;; simulate a DB default schema or session schema by including it in the connection
                               ;; details... see
                               ;; https://metaboat.slack.com/archives/C04DN5VRQM6/p1706219065462619?thread_ts=1706156558.940489&cid=C04DN5VRQM6
                               :schema "PUBLIC"
                               :schema-filters-type "inclusion"
                               :schema-filters-patterns "Test-Schema")
            db-name     (:db details)
            schema-name "Test-Schema"
            table-name  "Test-Table"
            field-name  "Test-ID"
            spec        (sql-jdbc.conn/connection-details->spec :snowflake details)]
        ;; create the snowflake DB
        (sql-jdbc.execute/do-with-connection-with-options
         :snowflake spec nil
         (fn [^java.sql.Connection conn]
           (doseq [stmt (letfn [(identifier [& args]
                                  (str/join \. (map #(str \" % \") args)))]
                          [(format "DROP DATABASE IF EXISTS %s;" (identifier db-name))
                           (format "CREATE DATABASE %s;" (identifier db-name))
                           (format "CREATE SCHEMA %s;" (identifier db-name schema-name))
                           (format "CREATE TABLE %s (%s INTEGER AUTOINCREMENT);" (identifier db-name schema-name table-name) (identifier field-name))
                           (format "GRANT SELECT ON %s TO PUBLIC;" (identifier db-name schema-name table-name))])]
             (jdbc/execute! {:connection conn} [stmt] {:transaction? false}))))
        ;; fetch metadata
        (mt/with-model-cleanup [:model/Database :model/Secret]
          (let [[database] (database/create-databases! [{:name db-name, :engine :snowflake, :details details}])]
            (is (= #{{:name table-name, :schema schema-name, :description nil}}
                   (without-estimates
                    (:tables (driver/describe-database :snowflake (driver.u/ensure-lib-database database))))))))))))

(deftest describe-database-views-test
  (mt/test-driver :snowflake
    (testing "describe-database views"
      (let [details (mt/dbdef->connection-details :snowflake :db (tx/map->DatabaseDefinition {:database-name (str "views_test_" (u.random/random-name))}))
            db-name (:db details)
            spec    (sql-jdbc.conn/connection-details->spec :snowflake details)]
        ;; create the snowflake DB
        (doseq [stmt [(format "DROP DATABASE IF EXISTS \"%s\";" db-name)
                      (format "CREATE DATABASE \"%s\";" db-name)]]
          (jdbc/execute! spec [stmt] {:transaction? false}))
        ;; create the DB object
        (mt/with-model-cleanup [:model/Database :model/Secret]
          (let [[database] (database/create-databases! [{:name db-name, :engine :snowflake, :details details}])
                sync!      #(sync/sync-database! (:id database))]
            ;; create a view
            (doseq [statement [(format "CREATE VIEW \"%s\".\"PUBLIC\".\"example_view\" AS SELECT 'hello world' AS \"name\";" db-name)
                               (format "GRANT SELECT ON \"%s\".\"PUBLIC\".\"example_view\" TO PUBLIC;" db-name)]]
              (jdbc/execute! spec [statement]))
            ;; now sync the DB
            (sync!)
            ;; now take a look at the Tables in the database, there should be an entry for the view
            (is (= [{:name "example_view"}]
                   (map (partial into {})
                        (t2/select [:model/Table :name] :db_id (u/the-id database)))))))))))

(defn- do-with-dynamic-table!
  [thunk]
  (mt/dataset (mt/dataset-definition
               "dynamic-db"
               [["metabase_users"
                 [{:field-name "name" :base-type :type/Text}]
                 [["mb_qnkhuat"]]]])
    (let [{{db-name :db, :as details} :details} (mt/db)]
      ;; TARGET_LAG = DOWNSTREAM instead of a time interval: nothing reads this table, so it never actually
      ;; needs to refresh. With a time-based lag, a test DB that leaks (e.g. a cancelled CI job skips
      ;; [[metabase.test.data.snowflake/after-run]]) keeps refreshing on that schedule forever.
      (jdbc/execute! (sql-jdbc.conn/connection-details->spec driver/*driver* details)
                     [(format "CREATE OR REPLACE DYNAMIC TABLE \"%s\".\"PUBLIC\".\"metabase_fan\" target_lag = DOWNSTREAM warehouse = 'COMPUTE_WH' AS
                              SELECT * FROM \"%s\".\"PUBLIC\".\"metabase_users\" WHERE \"%s\".\"PUBLIC\".\"metabase_users\".\"name\" LIKE 'MB_%%';"
                              db-name db-name db-name)])
      (sync/sync-database! (:id (t2/select-one :model/Database :id (mt/id))) {:scan :schema})
      (thunk))))

(defmacro with-dynamic-table!
  "Create a db with 2 tables: metabase_users and metabase_fan, in which metabase_fan is a dynamic table."
  [& body]
  `(do-with-dynamic-table! (fn [] ~@body)))

(deftest sync-dynamic-tables-test
  (testing "Should be able to sync dynamic tables"
    (mt/test-driver :snowflake
      (with-dynamic-table!
        (testing "both base tables and dynamic tables should be synced"
          (is (= #{"metabase_fan" "metabase_users"}
                 (t2/select-fn-set :name :model/Table :db_id (mt/id))))
          (testing "the fields for dynamic tables are synced correctly"
            (is (= #{{:name "name" :base_type :type/Text}
                     {:name "id" :base_type :type/BigInteger}}
                   (set (t2/select-fn-set identity [:model/Field :name :base_type]
                                          :table_id (t2/select-one-pk :model/Table :name "metabase_fan" :db_id (mt/id))))))))))))

(deftest dynamic-table-helpers-test
  (testing "test to make sure various methods called on dynamic tables work"
    (mt/test-driver :snowflake
      (with-dynamic-table!
        (sql-jdbc.execute/do-with-connection-with-options
         :snowflake
         (mt/id)
         nil
         (fn [conn]
           (let [dynamic-table (or (t2/select-one :model/Table :name "metabase_fan" :db_id (mt/id))
                                   (throw (ex-info "Failed to find dynamic table" {:database-id (mt/id)})))
                 normal-table  (or (t2/select-one :model/Table :name "metabase_users" :db_id (mt/id))
                                   (throw (ex-info "Failed to find normal table" {:database-id (mt/id)})))
                 db-name       (-> (mt/db) :details :db)]
             (testing "dynamic-table?"
               (testing "returns true for dynamic table"
                 (is (true? (#'driver.snowflake/dynamic-table? conn db-name (:schema dynamic-table) (:name dynamic-table)))))
               (testing "returns false for normal table"
                 (is (false? (#'driver.snowflake/dynamic-table? conn db-name (:schema normal-table) (:name normal-table)))))
               (testing "returns false if db-name is invalid, make sure we don't throw an exception"
                 (is (false? (#'driver.snowflake/dynamic-table? conn (mt/random-name) (:schema normal-table) (:name normal-table))))))
             (testing "sql-jdbc.describe-table/get-table-pks"
               (testing "returns empty array for dynamic table"
                 (is (= [] (sql-jdbc.describe-table/get-table-pks :snowflake conn db-name dynamic-table))))
               (testing "also works if db-name is nil"
                 (is (= [] (sql-jdbc.describe-table/get-table-pks :snowflake conn nil dynamic-table)))))
             (testing "driver/describe-fks returns empty set for dynamic table"
               (is (= #{}
                      (into #{}
                            (driver/describe-fks :snowflake
                                                 (lib.metadata/database (mt/metadata-provider))
                                                 {:schema-names [(:schema dynamic-table)]
                                                  :table-names  [(:name dynamic-table)]}))))))))))))

(deftest ^:parallel show-dynamic-tables-sql-test
  (testing "only the LIKE pattern escapes `_`; the IN SCHEMA identifiers stay raw (#78541)"
    (is (= "SHOW DYNAMIC TABLES LIKE 'MY\\_TABLE' IN SCHEMA \"MY_DB\".\"RAW_DATA\";"
           (#'driver.snowflake/show-dynamic-tables-sql "MY_DB" "RAW_DATA" "MY_TABLE")))))

(deftest ^:synchronized describe-fks-dynamic-table-check-test
  (testing "the FK path passes raw names to the dynamic table check (#78541)"
    (let [dynamic-table-args (atom nil)
          fk-args            (atom nil)]
      (mt/with-dynamic-fn-redefs [driver.snowflake/dynamic-table?
                                  (fn [_conn db-name schema table-name]
                                    (reset! dynamic-table-args [db-name schema table-name])
                                    false)
                                  sql-jdbc.sync/reducible-table-fks-from-jdbc-metadata
                                  (fn [_metadata db-name schema table-name]
                                    (reset! fk-args [db-name schema table-name])
                                    [])]
        (#'driver.snowflake/reducible-table-fks-from-jdbc-metadata
         (reify java.sql.Connection) (reify java.sql.DatabaseMetaData) "MY_DB" "RAW_DATA" "MY_TABLE"))
      (is (= ["MY_DB" "RAW_DATA" "MY_TABLE"] @dynamic-table-args))
      (testing "but still escapes for the JDBC metadata call, which treats them as patterns"
        (is (= ["MY_DB" "RAW\\_DATA" "MY\\_TABLE"] @fk-args))))))

(deftest ^:synchronized describe-table-fields-uuid-column-test
  (mt/test-driver :snowflake
    (testing "Snowflake tables with UUID columns should sync successfully (#71595)"
      (let [db-name    (#'driver.snowflake/db-name (lib.metadata/database (mt/metadata-provider)))
            table-name (str "uuid_test_" (u.random/random-name))]
        (sql-jdbc.execute/do-with-connection-with-options
         :snowflake
         (mt/id)
         nil
         (fn [^java.sql.Connection conn]
           (try
             (doseq [stmt [(format "CREATE OR REPLACE TABLE \"%s\".\"PUBLIC\".\"%s\" (\"uuid_col\" UUID, \"name\" VARCHAR, \"description\" VARCHAR);"
                                   db-name table-name)
                           (format "INSERT INTO \"%s\".\"PUBLIC\".\"%s\" VALUES ('a0eebc99-9c0b-4ef8-bb6d-6bb9bd380a11', 'test', 'a row');"
                                   db-name table-name)]]
               (jdbc/execute! {:connection conn} [stmt] {:transaction? false}))
             (let [table  {:name table-name :schema "PUBLIC"}
                   fields (sql-jdbc.sync/describe-table-fields :snowflake conn table db-name)]
               (testing "All columns including UUID should be synced"
                 (is (= #{"uuid_col" "name" "description"}
                        (into #{} (map :name) fields))))
               (testing "UUID column should have a usable base type"
                 (let [uuid-field (first (filter #(= "uuid_col" (:name %)) fields))]
                   (is (some? uuid-field)
                       "UUID column should exist as a synced field")
                   (when uuid-field
                     (is (isa? (:base-type uuid-field) :type/*)
                         "UUID column should have a valid base type")))))
             (finally
               (jdbc/execute! {:connection conn}
                              [(format "DROP TABLE IF EXISTS \"%s\".\"PUBLIC\".\"%s\";" db-name table-name)]
                              {:transaction? false})))))))))

;; marking this as quarantined is not enough; when run in CI it frequently causes
;; other unrelated tests to fail for reasons that are unclear. Disabling this
;; and the Belize test makes the unreliability go away.
(comment
  ;; Five related repro phases (v1-v5) share Snowflake connection setup and table-name lifecycle.
  ;; Splitting would multiply CI Snowflake setup cost. Kondo's warning is acknowledged.
  ^{:clj-kondo/ignore [:metabase/i-like-making-cams-eyes-bleed-with-horrifically-long-tests]}
  (deftest ^:synchronized create-or-replace-table-updates-effective-type-test
    (mt/test-driver :snowflake
      (testing "GHY-3388: when a column's database type changes via CREATE OR REPLACE TABLE
             (e.g. TEXT -> NUMBER via TRY_TO_NUMBER), sync should update effective_type to match
             the new base_type and clear stale coercion_strategy/semantic_type. Reproduces the
             in-place update path (repro v1 from the Linear issue) where Metabase's Field row is
             preserved across the schema change."
        (let [db-name    (#'driver.snowflake/db-name (lib.metadata/database (mt/metadata-provider)))
              table-name (str "ghy_3388_" (u.random/random-name))
              run-sql!   (fn [stmts]
                           (sql-jdbc.execute/do-with-connection-with-options
                            :snowflake
                            (mt/id)
                            nil
                            (fn [^java.sql.Connection conn]
                              (doseq [stmt stmts]
                                (jdbc/execute! {:connection conn} [stmt] {:transaction? false})))))
              qualified  (format "\"%s\".\"PUBLIC\".\"%s\"" db-name table-name)]
          (try
            ;; step 1: create the table with a TEXT column and insert rows. Quote identifiers so they
            ;; are preserved lowercase (Snowflake upper-cases unquoted identifiers).
            (run-sql! [(format "CREATE OR REPLACE TRANSIENT TABLE %s (\"id\" INTEGER, \"text_column\" TEXT);" qualified)
                       (format "INSERT INTO %s (\"id\", \"text_column\") VALUES (1, '100'), (2, '200'), (3, '300');" qualified)])
            ;; step 2: sync — Metabase creates Table + Field rows for our new table
            (sync/sync-database! (mt/id))
            (let [original-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)
                  _              (is (some? original-table) "table should be synced")
                  original-field (t2/select-one :model/Field :table_id (:id original-table) :name "text_column")]
              (testing "sanity check: text_column is text"
                (is (=? {:base_type      :type/Text
                         :effective_type :type/Text}
                        original-field)))
              ;; step 3: CREATE OR REPLACE the table, converting text_column to a number via TRY_TO_NUMBER
              (run-sql! [(format (str "CREATE OR REPLACE TABLE %s AS "
                                      "SELECT \"id\", TRY_TO_NUMBER(\"text_column\") AS \"text_column\" FROM %s;")
                                 qualified qualified)])
              ;; step 4: sync again
              (sync/sync-database! (mt/id))
              (let [new-field (t2/select-one :model/Field :id (:id original-field))]
                (testing "after sync, base_type and effective_type both reflect the new numeric column,
                       and stale coercion/semantic type are cleared"
                  ;; TRY_TO_NUMBER with no precision returns NUMBER(38,0) -> :type/BigInteger
                  (is (=? {:base_type         :type/BigInteger
                           :effective_type    :type/BigInteger
                           :coercion_strategy nil
                           :semantic_type     nil}
                          new-field))))
              ;; ----- repro v2 (clean state baseline): drop the table, wipe Metabase metadata for it,
              ;; recreate fresh as TEXT, sync, then CREATE OR REPLACE to numeric and sync again. The
              ;; field should end up with effective_type matching base_type. (In the Linear repro the
              ;; user observes the cast feature does not appear here — i.e. effective_type vs base_type
              ;; should be consistent and not stuck as text.)
              (run-sql! [(format "DROP TABLE IF EXISTS %s;" qualified)])
              (t2/delete! :model/Field :table_id (:id original-table))
              (t2/delete! :model/Table :id (:id original-table)))
            (run-sql! [(format "CREATE OR REPLACE TRANSIENT TABLE %s (\"id\" INTEGER, \"text_column\" TEXT);" qualified)
                       (format "INSERT INTO %s (\"id\", \"text_column\") VALUES (1, '100'), (2, '200'), (3, '300');" qualified)])
            (sync/sync-database! (mt/id))
            (run-sql! [(format (str "CREATE OR REPLACE TABLE %s AS "
                                    "SELECT \"id\", TRY_TO_NUMBER(\"text_column\", 38, 2) AS \"text_column\" FROM %s;")
                               qualified qualified)])
            (sync/sync-database! (mt/id))
            (let [fresh-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)
                  fresh-field (t2/select-one :model/Field :table_id (:id fresh-table) :name "text_column")]
              (testing "after fresh-state CREATE OR REPLACE to numeric, base_type and effective_type
                     both reflect the new numeric column"
                ;; TRY_TO_NUMBER(x, 38, 2) returns NUMBER(38,2) -> :type/Number on Snowflake
                (is (=? {:base_type         :type/Number
                         :effective_type    :type/Number
                         :coercion_strategy nil
                         :semantic_type     nil}
                        fresh-field)))
              ;; ----- repro v3: simulate the user setting a coercion strategy on the TEXT column
              ;; (via the UI cast-toggle) before the underlying type changes. When the DB column
              ;; becomes numeric natively, sync should clear the now-meaningless coercion strategy
              ;; and reset effective_type to match the new base_type. If sync leaves the coercion
              ;; sticky, effective_type will diverge from base_type — the observable GHY-3388 symptom.
              (run-sql! [(format "DROP TABLE IF EXISTS %s;" qualified)])
              (t2/delete! :model/Field :table_id (:id fresh-table))
              (t2/delete! :model/Table :id (:id fresh-table)))
            (run-sql! [(format "CREATE OR REPLACE TRANSIENT TABLE %s (\"id\" INTEGER, \"text_column\" TEXT);" qualified)
                       (format "INSERT INTO %s (\"id\", \"text_column\") VALUES (1, '100'), (2, '200'), (3, '300');" qualified)])
            (sync/sync-database! (mt/id))
            (let [pre-coerce-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)
                  pre-coerce-field (t2/select-one :model/Field :table_id (:id pre-coerce-table) :name "text_column")]
              ;; user enables coercion: this TEXT column is really an integer
              (t2/update! :model/Field :id (:id pre-coerce-field)
                          {:coercion_strategy :Coercion/String->Integer
                           :effective_type    :type/Integer})
              (run-sql! [(format (str "CREATE OR REPLACE TABLE %s AS "
                                      "SELECT \"id\", TRY_TO_NUMBER(\"text_column\") AS \"text_column\" FROM %s;")
                                 qualified qualified)])
              (sync/sync-database! (mt/id))
              (let [after-field (t2/select-one :model/Field :id (:id pre-coerce-field))]
                (testing "after the underlying TEXT column becomes a native number, the previously
                       user-set coercion strategy should be cleared and effective_type should
                       match the new base_type"
                  (is (=? {:base_type         :type/BigInteger
                           :effective_type    :type/BigInteger
                           :coercion_strategy nil
                           :semantic_type     nil}
                          after-field)))))
            ;; ----- repro v4: set coercion the way the PUT /api/field/:id endpoint does:
            ;; via upsert-user-settings, which writes to metabase_field_user_settings. That
            ;; row is overlaid back onto the field on every t2/update! via the
            ;; sync-user-settings before-update hook (merge non-nil user-settings over
            ;; field changes). v3 wrote only to metabase_field and so bypassed this
            ;; overlay; v4 exercises the real UI cast-toggle path.
            (run-sql! [(format "DROP TABLE IF EXISTS %s;" qualified)])
            (when-let [stale-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)]
              (t2/delete! :model/Field :table_id (:id stale-table))
              (t2/delete! :model/Table :id (:id stale-table)))
            (run-sql! [(format "CREATE OR REPLACE TRANSIENT TABLE %s (\"id\" INTEGER, \"text_column\" TEXT);" qualified)
                       (format "INSERT INTO %s (\"id\", \"text_column\") VALUES (1, '100'), (2, '200'), (3, '300');" qualified)])
            (sync/sync-database! (mt/id))
            (let [v4-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)
                  v4-field (t2/select-one :model/Field :table_id (:id v4-table) :name "text_column")]
              (field-user-settings/upsert-field-user-settings! v4-field
                                                               {:coercion_strategy :Coercion/String->Integer
                                                                :effective_type    :type/Integer})
              (t2/update! :model/Field :id (:id v4-field)
                          {:coercion_strategy :Coercion/String->Integer
                           :effective_type    :type/Integer})
              (run-sql! [(format (str "CREATE OR REPLACE TABLE %s AS "
                                      "SELECT \"id\", TRY_TO_NUMBER(\"text_column\") AS \"text_column\" FROM %s;")
                                 qualified qualified)])
              (sync/sync-database! (mt/id))
              (let [after-field         (t2/select-one :model/Field :id (:id v4-field))
                    after-user-settings (t2/select-one :model/FieldUserSettings :field_id (:id v4-field))]
                (testing "after CREATE OR REPLACE to numeric, the user-set coercion stored in
                       metabase_field_user_settings (via upsert-user-settings) should be
                       cleared so it doesn't overlay back on top of the synced field"
                  (is (=? {:base_type         :type/BigInteger
                           :effective_type    :type/BigInteger
                           :coercion_strategy nil
                           :semantic_type     nil}
                          after-field))
                  (is (=? {:effective_type    :type/BigInteger
                           :coercion_strategy nil
                           :semantic_type     nil}
                          after-user-settings)))))
            ;; ----- repro v5: same as v1 (in-place CREATE OR REPLACE TEXT -> NUMBER) but trigger
            ;; sync via sync/sync-table! — the function the per-table "Sync table now" UI button
            ;; calls. Goes through sync-table-metadata! -> sync-fields-for-table! instead of
            ;; sync-db-metadata! -> sync-fields!. Both reach the same sync-and-update! core, but
            ;; the OP's repro instructions said "Now sync the table" (singular), so this rules
            ;; out a code-path-specific bug at the entry point.
            (run-sql! [(format "DROP TABLE IF EXISTS %s;" qualified)])
            (when-let [stale-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)]
              (t2/delete! :model/Field :table_id (:id stale-table))
              (t2/delete! :model/Table :id (:id stale-table)))
            (run-sql! [(format "CREATE OR REPLACE TRANSIENT TABLE %s (\"id\" INTEGER, \"text_column\" TEXT);" qualified)
                       (format "INSERT INTO %s (\"id\", \"text_column\") VALUES (1, '100'), (2, '200'), (3, '300');" qualified)])
            (sync/sync-database! (mt/id))
            (let [v5-table (t2/select-one :model/Table :db_id (mt/id) :name table-name)
                  v5-field (t2/select-one :model/Field :table_id (:id v5-table) :name "text_column")]
              (run-sql! [(format (str "CREATE OR REPLACE TABLE %s AS "
                                      "SELECT \"id\", TRY_TO_NUMBER(\"text_column\") AS \"text_column\" FROM %s;")
                                 qualified qualified)])
              (sync/sync-table! v5-table)
              (let [after-field (t2/select-one :model/Field :id (:id v5-field))]
                (testing "sync-table! (the per-table UI button) should also reset effective_type
                       when the underlying column type changes"
                  (is (=? {:base_type         :type/BigInteger
                           :effective_type    :type/BigInteger
                           :coercion_strategy nil
                           :semantic_type     nil}
                          after-field)))))
            (finally
              (let [t (t2/select-one :model/Table :db_id (mt/id) :name table-name)]
                (when t
                  (u/ignore-exceptions (t2/delete! :model/Field :table_id (:id t)))
                  (u/ignore-exceptions (t2/delete! :model/Table :id (:id t)))))
              (u/ignore-exceptions
                (run-sql! [(format "DROP TABLE IF EXISTS %s;" qualified)])))))))))

(deftest ^:synchronized describe-table-test
  (mt/test-driver :snowflake
    (testing "make sure describe-table uses the NAME FROM DETAILS too"
      (is (=? {:name   "categories"
               :schema "PUBLIC"
               :fields [{:name                       "id"
                         :database-type              "NUMBER"
                         :base-type                  :type/BigInteger
                         :pk?                        true
                         :database-position          0
                         :database-is-auto-increment true
                         :database-is-nullable       false
                         :database-required          false
                         :json-unfolding             false}
                        {:name                       "name"
                         :database-type              "VARCHAR"
                         :base-type                  :type/Text
                         :database-position          1
                         :database-is-auto-increment false
                         :database-is-nullable       false
                         :database-required          true
                         :json-unfolding             false}]}
              (-> (driver/describe-table :snowflake (driver.u/ensure-lib-database (assoc (mt/db) :name "ABC")) (t2/select-one :model/Table :id (mt/id :categories)))
                  (update :fields (partial sort-by :name))))))))

(deftest ^:synchronized describe-fks-test
  (mt/test-driver :snowflake
    (testing "make sure describe-fks uses the NAME FROM DETAILS too"
      (let [table (t2/select-one [:model/Table :schema :name] :id (mt/id :venues))]
        (is (= [{:fk-table-schema "PUBLIC"
                 :fk-table-name   "venues"
                 :fk-column-name  "category_id"
                 :pk-table-schema "PUBLIC"
                 :pk-table-name   "categories"
                 :pk-column-name  "id"}]
               (into []
                     (driver/describe-fks
                      :snowflake
                      (driver.u/ensure-lib-database (-> (lib.metadata/database (mt/metadata-provider))
                                                        (assoc :name "ABC")))
                      {:schema-names [(:schema table)]
                       :table-names  [(:name table)]}))))))))

(deftest ^:parallel can-change-from-password-test
  (mt/test-driver
    :snowflake
    ;; the test DB authenticates with a private key, so give it a password to switch away from
    (let [details (assoc (:details (mt/db)) :password "test-password" :use-password true :auth-mode "password")
          pk-key "testing"]
      (is (=?
           {:user some?
            :password some?
            :private_key_file :hawk/key-not-present}
           (sql-jdbc.conn/connection-details->spec :snowflake details)))
      (is (=?
           {:user some?
            :password some?
            :private_key_file :hawk/key-not-present}
           ;; Before `use-password` password took precedence over a key file
           (sql-jdbc.conn/connection-details->spec :snowflake (assoc details :private-key-value pk-key))))
      (is (=?
           {:user some?
            :password :hawk/key-not-present
            :private_key_file some?}
           (sql-jdbc.conn/connection-details->spec :snowflake (assoc details :password nil :auth-mode "key-pair" :private-key-value pk-key))))
      (is (=?
           {:user some?
            :password :hawk/key-not-present
            :private_key_file some?}
           (sql-jdbc.conn/connection-details->spec :snowflake (assoc details :use-password false :auth-mode "key-pair" :private-key-value pk-key)))))))

(deftest can-connect-test
  (let [pk-key (mt/format-env-key (tx/db-test-env-var-or-throw :snowflake :pk-private-key))
        pk-user (tx/db-test-env-var :snowflake :pk-user)
        pk-db (tx/db-test-env-var :snowflake :pk-db "SNOWFLAKE_SAMPLE_DATA")]
    (mt/test-driver :snowflake
      (let [can-connect? (partial driver/can-connect? :snowflake)]
        (is (can-connect? (:details (mt/db)))
            "can-connect? should return true for normal Snowflake DB details")
        (let [original-query jdbc/query]
          ;; make jdbc/query return a falsey value, but should still be able to connect
          (with-redefs [jdbc/query (fn fake-jdbc-query
                                     ([db sql-params] (fake-jdbc-query db sql-params {}))
                                     ([db sql-params opts] (if (str/starts-with? sql-params "SHOW OBJECTS IN DATABASE")
                                                             nil
                                                             (original-query db sql-params (or opts {})))))]
            (is (can-connect? (:details (mt/db))))))
        (is (thrown?
             net.snowflake.client.api.exception.SnowflakeSQLException
             (can-connect? (assoc (:details (mt/db)) :db (mt/random-name))))
            "can-connect? should throw for Snowflake databases that don't exist (#9511)")
        (is (can-connect? (-> (:details (mt/db))
                              (assoc :host (str (get-in (mt/db) [:details :account])
                                                ".snowflakecomputing.com")
                                     :use-hostname true)
                              (dissoc :account)))
            "can-connect? with host and no account")
        (when (and pk-key pk-user)
          (mt/with-temp-file [pk-path]
            (mt/with-temp [:model/Secret {path-secret-id :id} {:name "Private key for Snowflake"
                                                               :kind :pem-cert
                                                               :source "file-path"
                                                               :value pk-path}
                           :model/Secret {upload-secret-id :id} {:name "Private key upload for Snowflake"
                                                                 :kind :pem-cert
                                                                 :source "uploaded"
                                                                 :value (u/string-to-bytes pk-key)}
                           :model/Secret {base64-upload-secret-id :id} {:name "Private key base64 upload for Snowflake"
                                                                        :kind :pem-cert
                                                                        :source "uploaded"
                                                                        :value (mt/bytes->base64-data-uri (u/string-to-bytes pk-key))}]
              (testing "private key authentication via uploaded keys or local key with path stored in a secret"
                (spit pk-path pk-key)
                (is (can-connect? (-> (:details (mt/db))
                                      (assoc :host (str (get-in (mt/db) [:details :account])
                                                        ".snowflakecomputing.com")
                                             :use-hostname true)
                                      (dissoc :password :account)
                                      (merge {:db pk-db :user pk-user} {:private-key-id path-secret-id})))
                    "can-connect? with pk, host and no account")
                (doseq [to-merge [;; uploaded string
                                  {:private-key-value pk-key
                                   :private-key-options "uploaded"}
                                  ;; uploaded byte array
                                  {:private-key-value (mt/bytes->base64-data-uri (u/string-to-bytes pk-key))
                                   :private-key-options "uploaded"}
                                  ;; uploaded byte array without private-key-options
                                  {:private-key-value (mt/bytes->base64-data-uri (u/string-to-bytes pk-key))}
                                  ;; saved local path
                                  {:private-key-id path-secret-id}
                                  ;; saved uploaded bytes
                                  {:private-key-id upload-secret-id}
                                  ;; saved base64
                                  {:private-key-id base64-upload-secret-id}]]
                  (let [details (-> (:details (mt/db))
                                    (dissoc :password)
                                    (merge {:db pk-db :user pk-user} to-merge))]
                    (is (can-connect? details))))))))))))

(deftest maybe-test-and-migrate-details!-test
  ;; We create very ambiguous database details and loop over which version should succeed on connect.
  (let [pk-key (mt/format-env-key (tx/db-test-env-var-or-throw :snowflake :pk-private-key))
        pk-user (tx/db-test-env-var-or-throw :snowflake :pk-user)
        pk-db (tx/db-test-env-var-or-throw :snowflake :pk-db "SNOWFLAKE_SAMPLE_DATA")]
    (mt/test-driver
      :snowflake
      (mt/dataset
        places-cam-likes
        (mt/with-temp-copy-of-db
          (mt/with-temp-file [pk-path]
            (mt/with-temp [:model/Secret {secret-id :id :as secret} {:name "Private key for Snowflake"
                                                                     :kind :pem-cert
                                                                     :source "file-path"
                                                                     :value pk-path}]
              (doseq [use-password [nil false true]
                      options [nil "uploaded" "local"]
                      :let [details (-> (mt/db)
                                        :details
                                        (merge {:db pk-db
                                                :user pk-user
                                                :use-password use-password
                                                :private-key-options options
                                                :private-key-value pk-key
                                                :private-key-path (str pk-path ".copy")
                                                :private-key-id secret-id}))
                            all-possible-details (driver/db-details-to-test-and-migrate :snowflake details)]
                      details-to-succeed all-possible-details
                      :let [uses-secret? (seq (set/intersection (m/remove-vals nil? details-to-succeed)
                                                                #{:private-key-id :private-key-path :private-key-value}))]]
                ;; Looping over all-possible-details and succeeding on details-to-succeed is stateful:
                ;;  If a password detail succeeds it will delete the secret, this resets it.
                (let [updated-secret (models.secret/upsert-secret-value! secret-id (:name secret) (:kind secret) (:source secret) (:value secret))]
                  (when (not= (:id updated-secret) secret-id)
                    (t2/update! :model/Secret :id (:id updated-secret) {:id secret-id})))
                (with-redefs [driver/can-connect? (fn [_ d] (= d (assoc details-to-succeed :engine :snowflake)))]
                  (testing (format "use-password: %s private-key-options: %s uses-secret? %s" use-password options uses-secret?)
                    (spit pk-path pk-key)
                    (is (= 3 (count all-possible-details)))
                    (t2/update! (t2/table-name :model/Database) :id (mt/id) {:details (json/encode details)})
                    (testing "Connection succeeds and migration occurs"
                      (log/with-no-logs
                        (log.capture/with-log-messages-for-level [messages [metabase.warehouses.models.database :info]]
                          (is (= details-to-succeed
                                 (database/maybe-test-and-migrate-details! (assoc (t2/select-one :model/Database :id (mt/id))
                                                                                  :details details))))
                          (let [success-re #"^Successfully connected, migrating to: (.*)"
                                msgs (messages)
                                migrating-to (edn/read-string (str/replace (:message (second msgs)) success-re "$1"))
                                success-keys (set (keys details-to-succeed))
                                [_ keys-removed _] (data/diff success-keys (set (keys details)))]
                            (is (=? [{:level :info, :message "Attempting to connect to 3 possible legacy details"}
                                     {:level :info, :message success-re}]
                                    msgs))
                            (is (= {:keys success-keys
                                    :keys-removed keys-removed}
                                   migrating-to))))
                        (let [migrated-details (:details (t2/select-one :model/Database :id (mt/id)))
                              expected-migrated (cond-> details-to-succeed
                                                  uses-secret? (assoc :private-key-id secret-id)
                                                  :always (dissoc :private-key-options :private-key-value :private-key-path))]
                          (testing "Migration persists as expected"
                            (is (= expected-migrated migrated-details)))
                          (testing "Migration results in unambiguous details"
                            (is (nil? (driver/db-details-to-test-and-migrate :snowflake migrated-details)))))
                        (testing "Secrets persist as expected"
                          (when uses-secret?
                            (let [source (case (:private-key-options details-to-succeed "local")
                                           "local" :file-path
                                           "uploaded" :uploaded)]
                              (is (=? {:value (u/string-to-bytes (if (= :file-path source)
                                                                   (:private-key-path details-to-succeed pk-path)
                                                                   pk-key))
                                       :source source}
                                      (secret/latest-for-id secret-id))))))))))))))))))

(deftest ^:synchronized pk-auth-custom-role-e2e-test
  (mt/test-driver
    :snowflake
    (let [account           (tx/db-test-env-var-or-throw :snowflake :account)
          warehouse         (tx/db-test-env-var-or-throw :snowflake :warehouse)
          ;; User with default role PULIC. To access the db custom role has to be used.
          user              (tx/db-test-env-var-or-throw :snowflake :rsa-role-test-custom-user)
          private-key-value (mt/format-env-key (tx/db-test-env-var-or-throw :snowflake :pk-private-key))
          db                (tx/db-test-env-var-or-throw :snowflake :rsa-role-test-db)
          database          {:name    "Snowflake RSA test DB custom"
                             :engine  :snowflake
                             ;; Details as collected from `api handler POST / database` are used.
                             :details {:role                nil
                                       :warehouse           warehouse
                                       :db                  db
                                       :password            nil
                                       :private-key-options "uploaded"
                                       :advanced-options    false
                                       :schema-filters-type "all"
                                       :account             account
                                       :private-key-value   (mt/bytes->base64-data-uri (u/string-to-bytes private-key-value))
                                       :tunnel-enabled      false
                                       :user                user}}]
      ;; TODO: We should make those message returned when role is incorrect more descriptive!
      (testing "Database can not be accessed with `nil` default role"
        (is (= "Looks like the Database name is incorrect."
               (:message (mt/user-http-request :crowberto :post 400 "database"
                                               database)))))
      (testing "Database can not be accessed with PUBLIC role (default)"
        (is (= "Looks like the Database name is incorrect."
               (:message (mt/user-http-request :crowberto :post 400 "database"
                                               (assoc-in database [:details :role] "PUBLIC"))))))
      (testing "Database can be created using specified role"
        ;; Map containing :details is expected to be database, hence considering request successful.
        (is (contains? (mt/user-http-request :crowberto :post 200 "database"
                                             (assoc-in database [:details :role]
                                                       (tx/db-test-env-var-or-throw :snowflake :rsa-role-test-role)))
                       :details))
        ;; As the request is asynchronous, wait for sync to complete.
        (Thread/sleep 7000))
      (let [[db :as dbs]       (t2/select :model/Database :name "Snowflake RSA test DB custom")
            [table :as tables] (t2/select :model/Table :db_id (:id db))
            fields             (t2/select :model/Field :table_id (:id table))]
        (testing "Created database is correctly synced"
          (testing "Application database contains one database, one table and one new field"
            (is (= 1 (count dbs)))
            (is (= 1 (count tables)))
            (is (= 2 (count fields)))))
        (testing "Querying the database returns expected results"
          (is (= [[1 "John Toucan Smith"]]
                 (mt/rows (qp/process-query {:database (:id db)
                                             :type :query
                                             :query {:source-table (:id table)}})))))
        ;; Cleanup
        (u/ignore-exceptions (t2/delete! :model/Database :id (:id db)))
        (u/ignore-exceptions (t2/delete! :model/Table :id (:id table)))
        (u/ignore-exceptions (t2/delete! :model/Field :id [:in (map :id fields)]))
        (u/ignore-exceptions (t2/delete! :model/FieldValues :field_id [:in (map :id fields)]))))))

(deftest ^:synchronized pk-auth-default-role-e2e-test
  (mt/test-driver
    :snowflake
    (let [account           (tx/db-test-env-var-or-throw :snowflake :account)
          warehouse         (tx/db-test-env-var-or-throw :snowflake :warehouse)
          ;; User with default role PULIC. To access the db custom role has to be used.
          user              (tx/db-test-env-var-or-throw :snowflake :rsa-role-test-default-user)
          private-key-value (mt/format-env-key (tx/db-test-env-var-or-throw :snowflake :pk-private-key))
          db                (tx/db-test-env-var-or-throw :snowflake :rsa-role-test-db)
          database          {:name    "Snowflake RSA test DB default"
                             :engine  :snowflake
                             ;; Details as collected from `api handler POST / database` are used.
                             :details {:role                nil
                                       :warehouse           warehouse
                                       :db                  db
                                       :password            nil
                                       :private-key-options "uploaded"
                                       :advanced-options    false
                                       :schema-filters-type "all"
                                       :account             account
                                       :private-key-value   (mt/bytes->base64-data-uri (u/string-to-bytes private-key-value))
                                       :tunnel-enabled      false
                                       :user                user}}]
      (testing "Database can be created using _default_ `nil` role"
        ;; Map containing :details is expected to be database, hence considering request successful.
        (is (contains? (mt/user-http-request :crowberto :post 200 "database" database)
                       :details))
        ;; As the request is asynchronous, wait for sync to complete.
        (Thread/sleep 7000))
      (let [[db :as dbs]       (t2/select :model/Database :name "Snowflake RSA test DB default")
            [table :as tables] (t2/select :model/Table :db_id (:id db))
            fields             (t2/select :model/Field :table_id (:id table))]
        (testing "Created database is correctly synced"
          (testing "Application database contains one database, one table and one new field"
            (is (= 1 (count dbs)))
            (is (= 1 (count tables)))
            (is (= 2 (count fields)))))
        (testing "Querying the database returns expected results"
          (is (= [[1 "John Toucan Smith"]]
                 (mt/rows (qp/process-query {:database (:id db)
                                             :type :query
                                             :query {:source-table (:id table)}})))))
        ;; Cleanup
        (u/ignore-exceptions (t2/delete! :model/Database :id (:id db)))
        (u/ignore-exceptions (t2/delete! :model/Table :id (:id table)))
        (u/ignore-exceptions (t2/delete! :model/Field :id [:in (map :id fields)]))
        (u/ignore-exceptions (t2/delete! :model/FieldValues :field_id [:in (map :id fields)]))))))

(deftest ^:parallel replacement-snippet-date-param-test
  (mt/test-driver :snowflake
    (qp.store/with-metadata-provider meta/metadata-provider
      (is (= {:replacement-snippet     "'2014-08-02'::date"
              :prepared-statement-args nil}
             (sql.params.substitution/->replacement-snippet-info :snowflake (lib/parsed-date-param "2014-08-02")))))))

(deftest report-timezone-test
  (mt/test-driver :snowflake
    (testing "Make sure temporal parameters are set and returned correctly when report-timezone is set (#11036, #39769)"
      (let [query {:database   (mt/id)
                   :type       :native
                   :native     {:query         "SELECT {{filter_date}}"
                                :template-tags {:filter_date {:name         "filter_date"
                                                              :display_name "Just A Date"
                                                              :type         "date"}}}
                   :parameters [{:type   "date/single"
                                 :target ["variable" ["template-tag" "filter_date"]]
                                 :value  "2014-08-02"}]}]
        (mt/with-native-query-testing-context query
          (letfn [(run-query []
                    (mt/rows (qp/process-query query)))]
            (testing "baseline"
              (is (= [["2014-08-02T00:00:00Z"]]
                     (run-query))))
            (testing "with report-timezone"
              (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
                (is (= [["2014-08-02T00:00:00-07:00"]]
                       (run-query)))))))))))

(deftest report-timezone-test-2
  (mt/test-driver :snowflake
    (testing "Make sure temporal values are returned correctly when report-timezone is set (#11036, #39769)"
      (let [query {:database   (mt/id)
                   :type       :native
                   :native     {:query         (str "SELECT {{filter_date}}, \"last_login\" "
                                                    (format "FROM \"%s\".\"PUBLIC\".\"users\" "
                                                            (test.data.snowflake/qualified-db-name
                                                             (tx/get-dataset-definition
                                                              (data.impl/resolve-dataset-definition *ns* 'test-data))))
                                                    "WHERE date_trunc('day', CAST(\"last_login\" AS timestamp))"
                                                    "    = date_trunc('day', CAST({{filter_date}} AS timestamp))")
                                :template-tags {:filter_date {:name         "filter_date"
                                                              :display_name "Just A Date"
                                                              :type         "date"}}}
                   :parameters [{:type   "date/single"
                                 :target ["variable" ["template-tag" "filter_date"]]
                                 :value  "2014-08-02"}]}]
        (mt/with-native-query-testing-context query
          (letfn [(run-query []
                    (mt/rows (qp/process-query query)))]
            (testing "baseline (no report-timezone set)"
              (is (= [["2014-08-02T00:00:00Z" "2014-08-02T12:30:00Z"]
                      ["2014-08-02T00:00:00Z" "2014-08-02T09:30:00Z"]]
                     (run-query))))
            (testing "with report timezone set"
              (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
                (is (= [["2014-08-02T00:00:00-07:00" "2014-08-02T12:30:00-07:00"]
                        ["2014-08-02T00:00:00-07:00" "2014-08-02T09:30:00-07:00"]]
                       (run-query)))))))))))

(defn- test-temporal-instance
  "Test that `java.time` instance `t` is set correctly (as a parameter) and returned correctly."
  [t expected]
  (mt/test-driver :snowflake
    (testing "(#11036, #39769)"
      (let [[sql & params] (sql.qp/format-honeysql :snowflake {:select [[(sql.qp/->honeysql :snowflake t) :t]]})
            query {:database (mt/id)
                   :type     :native
                   :native   {:query  sql
                              :params (vec params)}}]
        (mt/with-native-query-testing-context query
          (testing (format "\nt = ^%s %s" (.getName (class t)) (pr-str t))
            (is (= [expected]
                   (mt/first-row (qp/process-query query))))))))))

(deftest ^:parallel local-date-time-parameter-test
  (test-temporal-instance
   #t "2024-04-25T14:44:00"
   "2024-04-25T14:44:00Z"))

(deftest local-date-time-parameter-report-timezone-test
  (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
    (test-temporal-instance
     #t "2024-04-25T14:44:00"
     "2024-04-25T14:44:00-07:00")))

(deftest ^:parallel offset-date-time-parameter-test
  (test-temporal-instance
   #t "2024-04-25T14:44:00-07:00"
   "2024-04-25T21:44:00Z"))

(deftest offset-date-time-parameter-report-timezone-test
  (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
    (test-temporal-instance
     #t "2024-04-25T14:44:00-07:00"
     "2024-04-25T14:44:00-07:00")))

(deftest ^:synchronized zoned-date-time-parameter-test
  (test-temporal-instance
   #t "2024-04-25T14:44:00-07:00[US/Pacific]"
   "2024-04-25T21:44:00Z"))

(deftest zoned-date-time-parameter-report-timezone-test
  (mt/with-temporary-setting-values [report-timezone "US/Pacific"]
    (test-temporal-instance
     #t "2024-04-25T14:44:00-07:00[US/Pacific]"
     "2024-04-25T14:44:00-07:00")))

(deftest week-start-test
  (mt/test-driver :snowflake
    (testing "The WEEK_START session setting is correctly incorporated"
      (letfn [(run-dayofweek-query [date-str]
                (-> (mt/rows
                     (qp/process-query {:database   (mt/id)
                                        :type       :native
                                        :native     {:query         "SELECT DAYOFWEEK({{filter_date}})"
                                                     :template-tags {:filter_date {:name         "filter_date"
                                                                                   :display_name "Just A Date"
                                                                                   :type         "date"}}}
                                        :parameters [{:type   "date/single"
                                                      :target ["variable" ["template-tag" "filter_date"]]
                                                      :value  date-str}]}))
                    ffirst))]
        (testing "under the default value of 7 (Sunday)"
          (mt/with-temporary-setting-values [start-of-week :sunday]
            (is (= 1 (run-dayofweek-query "2021-01-10")) "Sunday (first day of the week)")
            (is (= 2 (run-dayofweek-query "2021-01-11")) "Monday (second day of the week)")))
        (testing "when we control it via the Metabase setting value"
          (mt/with-temporary-setting-values [start-of-week :monday]
            (is (= 7 (run-dayofweek-query "2021-01-10")) "Sunday (last day of week now)")
            (is (= 1 (run-dayofweek-query "2021-01-11")) "Monday (first day of week now)")))))))

(deftest first-day-of-week-test
  (mt/test-driver :snowflake
    (testing "Day-of-week should work correctly regardless of what the `start-of-week` Setting is set to (#20999)"
      (mt/dataset test-data
        (doseq [[start-of-week friday-int] [[:friday 1]
                                            [:monday 5]
                                            [:sunday 6]]]
          (mt/with-temporary-setting-values [start-of-week start-of-week]
            (let [query (mt/mbql-query people
                          {:breakout    [!day-of-week.birth_date]
                           :aggregation [[:count]]
                           :filter      [:= $birth_date "1986-12-12"]})]
              (mt/with-native-query-testing-context query
                (is (= [[friday-int 1]]
                       (mt/rows (qp/process-query query))))))))))))

(deftest ^:parallel normalize-test
  (mt/test-driver :snowflake
    (testing "details should be normalized coming out of the DB"
      (mt/with-temp [:model/Database db {:name    "Legacy Snowflake DB"
                                         :engine  :snowflake,
                                         :details {:account  "my-instance"
                                                   :regionid "us-west-1"}}]
        (is (= {:account "my-instance.us-west-1"}
               (:details db)))))))

(deftest normalize-use-password-test
  (mt/test-driver :snowflake
    (testing "details should be normalized coming out of the DB"
      (mt/with-model-cleanup [:model/Database :model/Secret]
        (mt/with-temp [:model/Database db1 {:name    "Legacy Snowflake DB"
                                            :engine  :snowflake,
                                            :details {:password "abc"}}
                       :model/Database db3 {:name    "Legacy Snowflake DB"
                                            :engine  :snowflake,
                                            :details {:use-password false
                                                      :password "abc"}}]
          (let [[db2] (database/create-databases! [{:name    "Legacy Snowflake DB"
                                                    :engine  :snowflake
                                                    :details {:password         "abc"
                                                              :private-key-path "def"}}])]
            (is (= {:password "abc" :use-password true :auth-mode "password"} (:details db1)))
            (is (=? {:password "abc" :private-key-id int? :use-password :hawk/key-not-present
                     :auth-mode "key-pair"}
                    (:details db2)))
            (is (= {:password "abc" :use-password false :auth-mode "key-pair"} (:details db3)))))))))

(deftest ^:parallel normalize-write-data-details-test
  (mt/test-driver :snowflake
    (testing "write-data-details should be normalized the same way as details"
      (testing "regionid normalization"
        (mt/with-temp [:model/Database db {:name "Snowflake DB with write details"
                                           :engine :snowflake
                                           :details {:account "my-instance"}
                                           :write_data_details {:account "write-instance"
                                                                :regionid "eu-west-2"}}]
          (is (= {:account "write-instance.eu-west-2"}
                 (:write_data_details db)))))
      (testing "use-password inference"
        (mt/with-temp [:model/Database db {:name "Snowflake DB with write pw"
                                           :engine :snowflake
                                           :details {:account "my-instance"}
                                           :write_data_details {:password "secret"}}]
          (is (= {:password "secret" :use-password true :auth-mode "password"}
                 (:write_data_details db))))))))

(deftest ^:parallel set-role-statement-test
  (testing "set-role-statement should return a parameterized USE ROLE command"
    (are [role expected] (= expected
                            (driver.sql-jdbc/set-role-statement :snowflake nil role))
      "MY_ROLE"                          ["USE ROLE identifier(?);" "MY_ROLE"]
      "ROLE123"                          ["USE ROLE identifier(?);" "ROLE123"]
      "lowercase_role"                   ["USE ROLE identifier(?);" "lowercase_role"]
      "Role.123"                         ["USE ROLE identifier(?);" "\"Role.123\""]
      "$role"                            ["USE ROLE identifier(?);" "\"$role\""]
      "Role-X"                           ["USE ROLE identifier(?);" "\"Role-X\""]
      ;; should escape quotes in role name
      "Role-X\"); DROP * FROM TABLE; --" ["USE ROLE identifier(?);" "\"Role-X\"\"); DROP * FROM TABLE; --\""])))

(deftest remark-test
  (testing "Queries should have a remark formatted as JSON appended to them with additional metadata"
    (mt/test-driver :snowflake
      (let [expected-map {"pulseId" nil
                          "serverId" (system/site-uuid)
                          "client" "Metabase"
                          "queryHash" "cb83d4f6eedc250edb0f2c16f8d9a21e5d42f322ccece1494c8ef3d634581fe2"
                          "queryType" "query"
                          "cardId" 1234
                          "dashboardId" 5678
                          "context" "ad-hoc"
                          "userId" 1000
                          "databaseId" (mt/id)}
            result-query (driver/prettify-native-form
                          :snowflake
                          (query->native!
                           (assoc
                            (mt/mbql-query users {:limit 2000})
                            :parameters [{:type   "id"
                                          :target [:dimension [:field (mt/id :users :id) nil]]
                                          :value  ["1" "2" "3"]}]
                            :info {:executed-by  1000
                                   :card-id      1234
                                   :dashboard-id 5678
                                   :context      :ad-hoc
                                   :query-hash   (byte-array [-53 -125 -44 -10 -18 -36 37 14 -37 15 44 22 -8 -39 -94 30
                                                              93 66 -13 34 -52 -20 -31 73 76 -114 -13 -42 52 88 31 -30])})))
            result-comment (second (re-find #"-- (\{.*\})" result-query))
            result-map (json/decode result-comment)]
        (is (= expected-map result-map))))))

(mt/defdataset dst-change
  [["dst_tz_test" [{:field-name "dtz"
                    :base-type :type/DateTimeWithTZ}]
    [["2023-09-30 23:59:59 +1000"]      ; September
     ["2023-10-01 00:00:00 +1000"]      ; October before DST starts
     ["2023-10-01 05:00:00 +1100"]      ; October after DST starts
     ["2023-11-01 05:00:00 +1100"]]]])  ; November

(deftest date-bucketing-test
  (testing "#37065"
    (mt/test-driver :snowflake
      (mt/dataset dst-change
        (let [metadata-provider (mt/metadata-provider)
              ds-tz-test (lib.metadata/table metadata-provider (mt/id :dst_tz_test))
              dtz        (lib.metadata/field metadata-provider (mt/id :dst_tz_test :dtz))
              query      (-> (lib/query metadata-provider ds-tz-test)
                             (lib/breakout dtz)
                             (lib/aggregate (lib/count)))]
          (mt/with-native-query-testing-context query
            (is (= [["2023-09-30T00:00:00+10:00" 1]
                    ["2023-10-01T00:00:00+10:00" 2]
                    ["2023-11-01T00:00:00+11:00" 1]]
                   (mt/with-temporary-setting-values [report-timezone "Australia/Sydney"]
                     (mt/rows (qp/process-query query)))))))))))

(deftest ^:parallel connection-str->parameters-test
  (testing "Returns nil for invalid connection string"
    (are [conn-str] (= nil (driver.snowflake/connection-str->parameters conn-str))
      nil "" "asdf" "snowflake:jdbc://x")))

(deftest ^:parallel connection-str->parameters-test-2
  (testing "Returns nil for valid strings of no parameters"
    (are [conn-str exp] (= exp (driver.snowflake/connection-str->parameters conn-str))
      "jdbc:snowflake://x.snowflakecomputing.com" nil
      "jdbc:snowflake://x.snowflakecomputing.com/" nil
      "jdbc:snowflake://x.snowflakecomputing.com/?" nil
      "jdbc:snowflake://x.snowflakecomputing.com/?x" nil)))

(deftest ^:parallel connection-str->parameters-test-3
  (testing "Returns decoded parameters"
    (let [role "!@#$%^&*()"]
      (is (= {"ROLE" role}
             (driver.snowflake/connection-str->parameters (str "jdbc:snowflake://x.snowflakecomputing.com/"
                                                               "?role=" (codec/url-encode role))))))))

(deftest ^:parallel connection-str->parameters-test-4
  (testing "Returns multiple url parameters"
    (let [role "!@#$%^&*()"]
      (is (= {"ROLE" role
              "FOO" "bar"}
             (driver.snowflake/connection-str->parameters (str "jdbc:snowflake://x.snowflakecomputing.com/"
                                                               "?role=" (codec/url-encode role)
                                                               "&foo=bar")))))))

(deftest ^:parallel connection-str->parameters-test-5
  (testing (str "Returns nothing for role suffixed keys "
                "(https://github.com/metabase/metabase/pull/43602#discussion_r1628043704)")
    (let [role "!@#$%^&*()"
          params (driver.snowflake/connection-str->parameters (str "jdbc:snowflake://x.snowflakecomputing.com/"
                                                                   "?asdfrole=" (codec/url-encode role)))]
      (is (not (contains? params "ROLE")))
      (is (contains? params "ASDFROLE")))))

(deftest ^:synchronized filter-on-variant-column-test
  (testing "We should still let you do various filter types on VARIANT (anything) columns (#45206)"
    (mt/test-driver :snowflake
      (let [variant-base-type (sql-jdbc.sync/database-type->base-type :snowflake :VARIANT)
            metadata-provider (lib.tu/merged-mock-metadata-provider
                               (mt/metadata-provider)
                               {:fields [{:id             (mt/id :venues :name)
                                          :base-type      variant-base-type
                                          :effective-type variant-base-type
                                          :database-type  "VARIANT"}]})
            venues            (lib.metadata/table metadata-provider (mt/id :venues))
            venues-name       (lib.metadata/field metadata-provider (mt/id :venues :name))
            venues-id         (lib.metadata/field metadata-provider (mt/id :venues :id))
            query             (lib/query metadata-provider venues)]
        (is (= variant-base-type
               (lib/type-of query venues-name)
               (lib/type-of query (lib/ref venues-name))))
        (let [query (-> query
                        (lib/expression "expr" (lib/regex-match-first venues-name "(Red)"))
                        (lib/order-by venues-id :asc)
                        (lib/limit 1))]
          (mt/with-native-query-testing-context query
            (is (= [[1 "Red Medicine" 4 10.0646 -165.374 3 "Red"]]
                   (mt/rows (qp/process-query query))))))))))

;;;;
;;;; GOOD DATETIMES IN BELIZE
;;;; Testing Snowflake timestamp types in relative date time filter.
;;;; (In Belize they know no DST anymore.)
;;;;

;; marking this as quarantined is not enough; when run in CI it frequently causes
;; other unrelated tests to fail for reasons that are unclear. Disabling this
;; and the create-or-replace-table-updates-effective-type-test test makes the
;; unreliability go away.
(comment
  (def ^:private belize-offset (t/zone-offset "-06:00"))

  (defn- rows-for-good-datetimes-in-belize
    []
    (let [number-of-points (* 4 3)
          today-dt (t/truncate-to (t/offset-date-time belize-offset) :days)
          first-dt-point (t/- today-dt (t/days 2))
          dt-points (for [i (range number-of-points)]
                      (t/+ first-dt-point (t/hours (* 6 i))))
          various-offset-strs ["-10:00" "-04:00" "+02:00" "+09:00"]]
      (mapv (fn [today-dt offset-str]
              (vector (t/with-offset-same-instant today-dt (t/zone-offset "Z"))
                      (t/with-offset-same-instant today-dt (t/zone-offset offset-str))
                      (t/local-date-time today-dt)
                    ;;;; Shift local date time for belize offset so timestamp_ltz has same instant as rest!
                      ;;   Even though later in the test the user with America/Belize timezone does the data loading,
                      ;;   the timestamps have to be adjusted.
                      ;;   I believe that it is because of either (1) us hardcoding the :timestamp connection property
                      ;;   to UTC (see the `connection-details->spec :snowflake`) or (2) the fact that the JVM timezone
                      ;;   is set to UTC.
                      (t/+ (t/local-date-time today-dt) (t/hours 6))))
            dt-points
            (cycle various-offset-strs))))

  ;; BEWARE: No cleanup is done atm. It is expected that every CI run creates its own instance of this database.
  (mt/defdataset good-datetimes-in-belize
    [["GOOD_DATETIMES" [{:field-name "IN_Z_OFFSET"
                         :base-type {:native "timestamptz"}}
                        {:field-name "IN_VARIOUS_OFFSETS"
                         :base-type {:native "timestamptz"}}
                        {:field-name "JUST_NTZ"
                         :base-type {:native "timestampntz"}}
                        {:field-name "JUST_LTZ"
                         :base-type {:native "timestampltz"}}]
      (rows-for-good-datetimes-in-belize)]])

  (deftest ^:parallel sync-datetime-types
    (mt/test-driver
      :snowflake
      (mt/dataset
        good-datetimes-in-belize
        (is (= [["id" "NUMBER" :type/BigInteger 0]
                ["IN_Z_OFFSET" "TIMESTAMPTZ" :type/DateTimeWithLocalTZ 1]
                ["IN_VARIOUS_OFFSETS" "TIMESTAMPTZ" :type/DateTimeWithLocalTZ 2]
                ["JUST_NTZ" "TIMESTAMPNTZ" :type/DateTime 3]
                ["JUST_LTZ" "TIMESTAMPLTZ" :type/DateTimeWithTZ 4]]
               (sort-by last
                        (into []
                              (map (juxt :name :database-type :base-type :database-position))
                              (fetch-metadata/fields-metadata (lib.metadata/database (mt/metadata-provider))))))))))

  ;; The test needs user with no report timezone set and database timezone other than UTC. That's the reason for redefs
  ;; prior to dataset generation.
  (deftest ^:synchronized correct-timestamp-type-querying-test
    (mt/test-driver
      :snowflake
      (let [original-set-current-user-timezone! @#'test.data.snowflake/set-current-user-timezone!
            original-dbdef->connection-details (get-method tx/dbdef->connection-details :snowflake)]
        ;; load dataset as the default user before we switch to the belize-based
        ;; user who may not have permission to create the dataset
        (mt/dataset good-datetimes-in-belize
          (mt/id :GOOD_DATETIMES))
        (with-redefs [test.data.snowflake/set-current-user-timezone!
                      (fn [_timezone]
                        (original-set-current-user-timezone! "America/Belize"))
                      tx/dbdef->connection-details
                      (fn [driver connection-type database-definition]
                        (-> (original-dbdef->connection-details driver connection-type database-definition)
                            (assoc :user "BELIZE_PERSON")))]
          (mt/with-temporary-setting-values [report-timezone "America/Belize"]
            (mt/dataset
              good-datetimes-in-belize
              (testing "Expected data is returned using yesterday filter"
                (let [yesterday-first     (t/- (t/truncate-to (t/offset-date-time belize-offset) :days) (t/days 1))
                      yesterday-last      (t/+ yesterday-first (t/hours 18))
                      yesterday-first-str (t/format :iso-offset-date-time yesterday-first)
                      yesterday-last-str  (t/format :iso-offset-date-time yesterday-last)]
                  (doseq [[tested-field-kw base-type database-type]
                          [[:IN_Z_OFFSET        :type/DateTimeWithLocalTZ "timestamptz"]
                           [:IN_VARIOUS_OFFSETS :type/DateTimeWithLocalTZ "timestamptz"]
                           [:JUST_NTZ           :type/DateTime            "timestampntz"]
                           [:JUST_LTZ           :type/DateTimeWithTZ      "timestampltz"]]
                          :let [tested-field [:field (mt/id :GOOD_DATETIMES tested-field-kw) {:base-type base-type}]]]
                    (testing (str "on column type " database-type)
                      (let [rows (mt/rows (qp/process-query
                                           {:database (mt/id)
                                            :type     :query
                                            :query {:source-table (mt/id :GOOD_DATETIMES)
                                                    :fields [tested-field]
                                                    :filter [:time-interval tested-field -1 :day]
                                                    :order-by [[tested-field :asc]]}}))]
                        (testing "Correct rows count returned"
                          (is (= 4 (count rows))))
                        (testing "First row has expected values"
                          (is (= yesterday-first-str
                                 (ffirst rows))))
                        (testing "Last row has expected values"
                          (is (= yesterday-last-str
                                 (ffirst (reverse rows)))))))
                    (testing "Rows should be properly allocated to days"
                      (let [tested-day (assoc-in tested-field [2 :temporal-unit] :day)
                            tested-minute (assoc-in tested-field [2 :temporal-unit] :minute)]
                        (is (=? [[string? 4] [string? 4] [string? 4]]
                                (mt/rows
                                 (qp/process-query
                                  (mt/mbql-query nil
                                    {:source-table (mt/id :GOOD_DATETIMES)
                                     :aggregation [[:count]]
                                     :breakout [tested-day]})))))
                        (is (= [[yesterday-first-str 4 yesterday-first-str yesterday-last-str]]
                               (mt/rows
                                (qp/process-query
                                 (mt/mbql-query nil
                                   {:source-table (mt/id :GOOD_DATETIMES)
                                    :aggregation [[:count]
                                                  [:min tested-minute]
                                                  [:max tested-minute]]
                                    :breakout [tested-day]
                                    :filter [:= tested-field (t/format :iso-local-date yesterday-last)]})))))))))))))))))

(deftest ^:parallel snowflake-all-auth-combos-test
  (mt/test-driver
    :snowflake
    (let [dbdef (tx/get-dataset-definition (data.impl/resolve-dataset-definition *ns* 'test-data))
          details (dissoc (tx/dbdef->connection-details :snowflake :db dbdef) :password)]
      (doseq [password [nil :password]
              private-key-value [nil :private-key-value]
              private-key-path [nil :private-key-path]
              private-key-id [nil :private-key-id]
              options [nil "uploaded" "local"]
              use-password [nil true false]
              :when (< 1 (count (remove nil? [password private-key-path private-key-value private-key-id])))
              :let [idxs [password private-key-value private-key-path private-key-id options use-password]
                    new-details (m/assoc-some details
                                              :password password
                                              :private-key-value private-key-value
                                              :private-key-path private-key-path
                                              :private-key-id private-key-id
                                              :private-key-options options
                                              :use-password use-password)
                    result (some->> (driver/db-details-to-test-and-migrate :snowflake new-details)
                                    (map (comp :auth meta)))]]
        (testing "password takes precedence if use-password is true"
          (when (and password use-password)
            (is (= :password (first result))
                (str [idxs result]))))
        (testing "password comes last if use-password is false or nil"
          (when (and password (not use-password))
            (is (= :password (last result))
                (str [idxs result]))))
        (testing "path is preferred if options is local"
          (when (and (= "local" options) private-key-value private-key-path)
            (is (= :private-key-path (m/find-first #{:private-key-path :private-key-value} result))
                (str [idxs result]))))
        (testing "value is preferred if options is nil or uploaded"
          (when (and (not= "local" options) private-key-value private-key-path)
            (is (= :private-key-value (m/find-first #{:private-key-path :private-key-value} result))
                (str [idxs result]))))
        (testing "ID is checked last if path or value exists"
          (when (or (and private-key-value private-key-id)
                    (and private-key-path private-key-id))
            (is (= :private-key-id (m/find-first #{:private-key-path :private-key-value :private-key-id} (reverse result)))
                (str [idxs result]))))))))

(deftest ^:parallel have-select-privelege?-timeout-test
  (mt/test-driver :snowflake
    (let [{schema :schema, table-name :name} (t2/select-one :model/Table :id (mt/id :checkins))]
      (qp.store/with-metadata-provider (mt/id)
        (testing "checking select privilege defaults to allow on timeout (#56737)"
          (mt/with-dynamic-fn-redefs [sql-jdbc.describe-database/simple-select-probe-query (constantly ["SELECT SYSTEM$WAIT(3, 'SECONDS')"])]
            (binding [sql-jdbc.describe-database/*select-probe-query-timeout-seconds* 1]
              (sql-jdbc.execute/do-with-connection-with-options
               driver/*driver*
               (mt/id)
               nil
               (fn [^java.sql.Connection conn]
                 (is (true? (sql-jdbc.sync.interface/have-select-privilege?
                             driver/*driver* conn schema table-name))))))))))))

(defn- get-db-priv-key
  "Returns a SHA-256 digest of the resolved private key file for `db`."
  [db]
  (-> (:details db)
      (#'driver.snowflake/key-pair-jdbc-properties)
      :private_key_file
      slurp
      (.getBytes "UTF-8")
      buddy-hash/sha256
      codecs/bytes->hex))

(defn- get-priv-key-details [details pk-user priv-key-var]
  (let [priv-key (tx/db-test-env-var-or-throw :snowflake priv-key-var)]
    (merge (dissoc details :password)
           {:user pk-user
            :private-key-options "uploaded"
            :private-key-value (mt/priv-key->base64-uri priv-key)
            :use-password false})))

(comment
  (deftest private-key-file-updated-test
    (mt/test-driver :snowflake
      (let [details (assoc (:details (mt/db)) :role "ACCOUNTADMIN")
            pk-user (mt/random-name)
            pub-key (tx/db-test-env-var-or-throw :snowflake :pk-public-key)
            rsa-details (get-priv-key-details details pk-user :pk-private-key)
            pub-key-2 (tx/db-test-env-var-or-throw :snowflake :pk-public-key-2)
            rsa-details-2 (get-priv-key-details details pk-user :pk-private-key-2)]
        (tx/with-temp-db-user! driver/*driver* details pk-user
          (testing "healthcheck after updating db with new private key file should work correctly"
            (mt/with-temp [:model/Database rsa-db {:engine :snowflake :details rsa-details}]
              ;; set the public key for the db user
              (test.data.snowflake/set-user-public-key details pk-user pub-key)
              ;; assert we can connect to the db with the original rsa details
              (is (= {:status "ok"} (mt/user-http-request :crowberto :get 200 (str "database/" (:id rsa-db) "/healthcheck"))))
              ;; update the snowflake rsa user to use the new public key
              (test.data.snowflake/set-user-public-key details pk-user pub-key-2)
              ;; assert we can no longer connect with the original rsa details
              (let [resp (mt/user-http-request :crowberto :get 200 (str "database/" (:id rsa-db) "/healthcheck"))]
                (is (= "error" (:status resp)))
                (is (str/starts-with? (:message resp) "JWT token is invalid.")))
              ;; update the database details to use the new rsa details
              (mt/user-http-request :crowberto :put 200 (str "database/" (:id rsa-db)) {:details rsa-details-2})
              ;; assert we can connect to the db with the new rsa details
              (is (= {:status "ok"} (mt/user-http-request :crowberto :get 200 (str "database/" (:id rsa-db) "/healthcheck"))))))
          (testing "publishing a db update event when details have changed notifies the db it was updated and clears the secret file memoization"
            (mt/with-temp [:model/Database rsa-db {:engine :snowflake :details rsa-details}]
              (let [original-priv-key (get-db-priv-key rsa-db)
                    updating-rsa-db (merge rsa-db {:details rsa-details-2})
                    _ (t2/update! :model/Database :id (:id rsa-db) updating-rsa-db)
                    details-changed? (not= (:details rsa-db) (:details updating-rsa-db))
                    new-rsa-db (t2/select-one :model/Database :id (:id rsa-db))
                    priv-key-after-update (get-db-priv-key new-rsa-db)
                    _ (events/publish-event! :event/database-update {:object new-rsa-db
                                                                     :user-id 1
                                                                     :previous-object rsa-db
                                                                     :details-changed? details-changed?})
                    priv-key-after-event (get-db-priv-key new-rsa-db)]
                (is (= rsa-db new-rsa-db))
                (is (true? details-changed?))
                (is (= original-priv-key priv-key-after-update))
                (is (not= priv-key-after-update priv-key-after-event))))))))))

(deftest ^:parallel type->database-type-test
  (testing "type->database-type multimethod returns correct Snowflake types"
    (are [base-type expected] (= expected (driver/type->database-type :snowflake base-type))
      :type/Array              [:ARRAY]
      :type/Boolean            [:BOOLEAN]
      :type/Date               [:DATE]
      :type/DateTime           [:DATETIME]
      :type/DateTimeWithLocalTZ [:TIMESTAMPTZ]
      :type/DateTimeWithTZ     [:TIMESTAMPLTZ]
      :type/Decimal            [:DECIMAL]
      :type/Float              [:DOUBLE]
      :type/Number             [:BIGINT]
      :type/Integer            [:INTEGER]
      :type/Text               [:TEXT]
      :type/Time               [:TIME])))

(deftest ^:parallel snowflake-string-filter-tests
  (mt/test-driver :snowflake
    (let [mp (mt/metadata-provider)
          products (lib.metadata/table mp (mt/id :products))
          products-category (lib.metadata/field mp (mt/id :products :category))
          products-name (lib.metadata/field mp (mt/id :products :title))
          products-id (lib.metadata/field mp (mt/id :products :id))
          filter-query (fn [filter]
                         (-> (lib/query mp products)
                             (lib/filter filter)
                             (lib/order-by products-id :asc)
                             (lib/limit 3)
                             (lib/with-fields [products-id products-name products-category])))]
      (doseq [[msg filter exp-filter exp-rows] [["case insensitive contains has rows"
                                                 (-> (lib/contains products-category "GET")
                                                     lib/ignore-case)
                                                 "CONTAINS(LOWER(\"PUBLIC\".\"products\".\"category\"), 'get')"
                                                 [[5 "Enormous Marble Wallet" "Gadget"]
                                                  [9 "Practical Bronze Computer" "Widget"]
                                                  [11 "Ergonomic Silk Coat" "Gadget"]]]
                                                ["case sensitive contains has rows"
                                                 (lib/contains products-category "Gad")
                                                 "CONTAINS(\"PUBLIC\".\"products\".\"category\", 'Gad')"
                                                 [[5 "Enormous Marble Wallet" "Gadget"]
                                                  [11 "Ergonomic Silk Coat" "Gadget"]
                                                  [16 "Incredible Bronze Pants" "Gadget"]]]
                                                ["case sensitive contains with no rows"
                                                 (lib/contains products-category "gad")
                                                 "CONTAINS(\"PUBLIC\".\"products\".\"category\", 'gad')"
                                                 []]
                                                ["case insensitive starts with has rows"
                                                 (-> (lib/starts-with products-category "GAD")
                                                     lib/ignore-case)
                                                 "STARTSWITH(LOWER(\"PUBLIC\".\"products\".\"category\"), 'gad')"
                                                 [[5 "Enormous Marble Wallet" "Gadget"]
                                                  [11 "Ergonomic Silk Coat" "Gadget"]
                                                  [16 "Incredible Bronze Pants" "Gadget"]]]
                                                ["case sensitive starts with has rows"
                                                 (lib/starts-with products-category "Gad")
                                                 "STARTSWITH(\"PUBLIC\".\"products\".\"category\", 'Gad')"
                                                 [[5 "Enormous Marble Wallet" "Gadget"]
                                                  [11 "Ergonomic Silk Coat" "Gadget"]
                                                  [16 "Incredible Bronze Pants" "Gadget"]]]
                                                ["case sensitive starts with has no rows"
                                                 (lib/starts-with products-category "gad")
                                                 "STARTSWITH(\"PUBLIC\".\"products\".\"category\", 'gad')"
                                                 []]
                                                ["case insensitive ends with has rows"
                                                 (-> (lib/ends-with products-category "GET")
                                                     lib/ignore-case)
                                                 "ENDSWITH(LOWER(\"PUBLIC\".\"products\".\"category\"), 'get')"
                                                 [[5 "Enormous Marble Wallet" "Gadget"]
                                                  [9 "Practical Bronze Computer" "Widget"]
                                                  [11 "Ergonomic Silk Coat" "Gadget"]]]
                                                ["case sensitive ends with has rows"
                                                 (lib/ends-with products-category "get")
                                                 "ENDSWITH(\"PUBLIC\".\"products\".\"category\", 'get')"
                                                 [[5 "Enormous Marble Wallet" "Gadget"]
                                                  [9 "Practical Bronze Computer" "Widget"]
                                                  [11 "Ergonomic Silk Coat" "Gadget"]]]
                                                ["case sensitive ends with has no rows"
                                                 (lib/ends-with products-category "GET")
                                                 "ENDSWITH(\"PUBLIC\".\"products\".\"category\", 'GET')"
                                                 []]]]
        (testing msg
          (let [result (qp/process-query (filter-query filter))]
            (is (str/includes? (-> result :data :native_form :query) exp-filter))
            (is (= exp-rows (mt/rows result)))))))))

(def ^:private breakout-payload
  "A value that closes a Snowflake string literal early unless its backslash is escaped: `a\\' or 1=1 -- `.
  Kept all-lowercase so the case-insensitive filters, which lower-case the value, expect the same literal."
  "a\\' or 1=1 -- ")

(def ^:private escaped-breakout-payload
  "[[breakout-payload]] correctly escaped: the `\\` is doubled so it cannot escape anything, and the `'` is doubled,
  so the payload stays inside the literal."
  "a\\\\'' or 1=1 -- ")

(deftest ^:parallel inline-value-string-test
  (testing "inlined string literals escape the backslash as well as the quote"
    ;; Snowflake treats `\` as an escape character inside a string literal, so doubling `'` alone (the default
    ;; `[:sql String]` behaviour) lets a value like `a\'` close the literal early and run the rest as SQL.
    (are [s expected] (= expected (sql.qp/inline-value :snowflake s))
      "Tito's Tacos"   "'Tito''s Tacos'"           ; 'Tito''s Tacos'
      "'"              "''''"                      ; ''''
      "back\\slash"    "'back\\\\slash'"           ; 'back\\slash'
      "trailing\\"     "'trailing\\\\'"            ; 'trailing\\'
      breakout-payload (str \' escaped-breakout-payload \'))))

;;; `contains` / `starts-with` / `ends-with` are an additional carrier for the escaping defect above, and a
;;; very common one. On the generic SQL path they compile to `LIKE <pattern>`, and `sql.qp/generate-pattern` runs
;;; `escape-like-pattern` on the value first -- which doubles `\` and so happens to neutralise this payload shape.
;;; Snowflake overrides all three to its native scalar functions instead, so `generate-pattern` never runs and the
;;; value reaches ordinary function-argument position unescaped. Only [[sql.qp/inline-value]] stands between it and
;;; the SQL text.
(deftest string-filter-inline-escaping-test
  ;; no Snowflake warehouse needed -- this only compiles the query -- but the QP pipeline reads the app DB
  (mt/initialize-if-needed! :db)
  (testing "a string filter value cannot break out of the literal when compiled with inline parameters"
    (let [mp       (lib.tu/merged-mock-metadata-provider
                    meta/metadata-provider
                    {:database {:engine :snowflake, :details {:db "test-data"}}})
          venues   (lib.metadata/table mp (meta/id :venues))
          name-col (lib.metadata/field mp (meta/id :venues :name))
          compile! (fn [filter-clause]
                     (:query (qp.compile/compile-with-inline-parameters
                              (-> (lib/query mp venues)
                                  (lib/filter filter-clause)))))]
      (doseq [[msg filter-clause expected]
              [["contains"                     (lib/contains name-col breakout-payload)
                (format "CONTAINS(\"PUBLIC\".\"VENUES\".\"NAME\", '%s')" escaped-breakout-payload)]
               ["starts-with"                  (lib/starts-with name-col breakout-payload)
                (format "STARTSWITH(\"PUBLIC\".\"VENUES\".\"NAME\", '%s')" escaped-breakout-payload)]
               ["ends-with"                    (lib/ends-with name-col breakout-payload)
                (format "ENDSWITH(\"PUBLIC\".\"VENUES\".\"NAME\", '%s')" escaped-breakout-payload)]
               ["case-insensitive contains"    (lib/ignore-case (lib/contains name-col breakout-payload))
                (format "CONTAINS(LOWER(\"PUBLIC\".\"VENUES\".\"NAME\"), '%s')" escaped-breakout-payload)]
               ["case-insensitive starts-with" (lib/ignore-case (lib/starts-with name-col breakout-payload))
                (format "STARTSWITH(LOWER(\"PUBLIC\".\"VENUES\".\"NAME\"), '%s')" escaped-breakout-payload)]
               ["case-insensitive ends-with"   (lib/ignore-case (lib/ends-with name-col breakout-payload))
                (format "ENDSWITH(LOWER(\"PUBLIC\".\"VENUES\".\"NAME\"), '%s')" escaped-breakout-payload)]]]
        (testing msg
          (is (str/includes? (compile! filter-clause) expected)))))))

(deftest ^:parallel discrete-percentile-test
  (sql.qp-test-util/test-percentile-sql {:engine :snowflake, :details {:db "test-data"}}
                                        sql.qp-test-util/standard-percentile-sql))

(deftest ^:parallel snowflake-collate-comparison-test
  (mt/test-driver :snowflake
    (let [mp (mt/metadata-provider)
          products (lib.metadata/table mp (mt/id :products))
          collation-query (fn [collation]
                            (let [query (-> (lib/query mp products)
                                            (lib/expression "contains_result" (lib/contains (lib/collate "café" collation) "CAFE"))
                                            (lib/limit 1))
                                  contains-expr (lib/expression-ref query "contains_result")]
                              (lib/with-fields query [contains-expr])))]
      (doseq [[collation exp-filter exp-rows] [["en-ci-ai"
                                                "CONTAINS(COLLATE('café', 'en-ci-ai'), 'CAFE')"
                                                [[true]]]
                                               ["en-ci"
                                                "CONTAINS(COLLATE('café', 'en-ci'), 'CAFE')"
                                                [[false]]]]]
        (let [result (qp/process-query (collation-query collation))]
          (is (str/includes? (-> result :data :native_form :query) exp-filter))
          (is (= exp-rows (mt/rows result))))))))

(deftest snowflake-with-dbname-in-details-gets-synced-test
  ;; This test calls driver/describe-database which queries Snowflake directly.
  ;; Requires real sync (not fake-sync) so tables actually exist in Snowflake.
  (testing "db with a valid db and an invalid dbname in details should be synced with db correctly"
    (mt/test-driver :snowflake
      (mt/dataset airports
        (tx/with-driver-supports-feature! [:snowflake :test/use-fake-sync false]
          (let [priv-key-val (mt/priv-key->base64-uri (tx/db-test-env-var-or-throw :snowflake :private-key))
                details      (-> (:details (mt/db))
                                 (dissoc :private-key-id)
                                 (assoc :private-key-options "uploaded")
                                 (assoc :private-key-value priv-key-val)
                                 (assoc :use-password false)
                                 (assoc :dbname nil))]
            (mt/with-model-cleanup [:model/Database :model/Secret]
              (let [[db] (database/create-databases! [{:name (mt/random-name), :engine :snowflake, :details details}])]
                ;; we would ideally check = here, but there are some other completely
                ;; unrelated tests which create tables in the PUBLIC schema and
                ;; fail to clean them up correctly, manifesting as failure here
                (is (set/subset?
                     #{{:name "continent",    :schema "PUBLIC", :description nil}
                       {:name "municipality", :schema "PUBLIC", :description nil}
                       {:name "region",       :schema "PUBLIC", :description nil}
                       {:name "country",      :schema "PUBLIC", :description nil}
                       {:name "airport",      :schema "PUBLIC", :description nil}}
                     (without-estimates
                      (:tables (driver/describe-database :snowflake (driver.u/ensure-lib-database db))))))))))))))

;;; ------------------------------------------------ Fake Sync Tests ------------------------------------------------
;; Tests to validate that fake sync produces correct metadata for Snowflake.
;; The key difference from Redshift: Snowflake uses plain table names ("venues") because each
;; dataset has its own database, while Redshift uses qualified names ("test_data_venues").

(deftest ^:parallel fake-sync-transformation-test
  (mt/test-driver :snowflake
    (testing "Snowflake fake-sync uses plain table names (not qualified)"
      ;; Snowflake has separate databases per dataset, so tables are just "users"
      ;; not "transform_test_users" like Redshift which shares a single database.
      (let [dbdef {:database-name "transform-test"
                   :table-definitions [{:table-name        "users"
                                        :field-definitions [{:field-name "name" :base-type :type/Text}]}]}
            rows  (@#'test.get-or-create/dbdef->fake-sync-rows :snowflake 123 dbdef)
            table (:table-row (first rows))]
        (is (= "users" (:name table)) "Should be plain name, not 'transform_test_users'")
        (is (= "PUBLIC" (:schema table)))))))

(deftest ^:parallel hour-bucketing-time-field-in-source-query-test
  (testing "Hour group-by on time fields from a source query should work (#68065)"
    (mt/test-driver :snowflake
      (mt/dataset time-test-data
        (let [mp         (mt/metadata-provider)
              users      (lib.metadata/table mp (mt/id :users))
              time-field (lib.metadata/field mp (mt/id :users :last_login_time))
              ;; Build a two-stage query: the first stage selects the time field,
              ;; the second stage groups it by :hour. In the second stage the field is
              ;; referenced by name (string), not by integer ID — this is where the bug
              ;; manifests: field-metadata is nil and database-type info is lost, causing
              ;; Snowflake to incorrectly cast to TIMESTAMPNTZ.
              query      (-> (lib/query mp users)
                             (lib/with-fields [time-field])
                             lib/append-stage
                             (notebook-helpers/add-breakout
                              "Summaries" "Last Login Time"
                              {:col-fn #(lib/with-temporal-bucket % :hour)}))]
          (mt/with-native-query-testing-context query
            (is (some? (mt/rows (qp/process-query query)))
                "Hour bucketing on a time field from a source query should not error")))))))

(deftest ^:parallel compile-create-index-test
  (testing "clustering renders ALTER TABLE ... CLUSTER BY with quoted identifiers"
    (is (= [["ALTER TABLE \"sch\".\"t\" CLUSTER BY (\"category\", \"price\")"]]
           (driver/compile-create-index :snowflake "sch" "t"
                                        {:kind :clustering :name "by_cat"
                                         :columns [{:name "category"} {:name "price"}]}))))
  (testing "a SQL-injection payload in a clustering column is quoted+escaped, so it can only ever be an identifier"
    (is (= [["ALTER TABLE \"t\" CLUSTER BY (\"c\"\"; DROP TABLE x; --\")"]]
           (driver/compile-create-index :snowflake nil "t"
                                        {:kind :clustering :name "by_cat"
                                         :columns [{:name "c\"; DROP TABLE x; --"}]})))))

(deftest ^:parallel upload-type->database-type-test
  (testing "upload types render to the expected Snowflake DDL via the generic create-table! path"
    ;; End-to-end behavior is covered by [[metabase.upload.impl-test]].
    (let [column-type (fn [upload-type]
                        (driver/upload-type->database-type :snowflake upload-type))]
      (is (= (str "CREATE TABLE \"PUBLIC\".\"test_uploads\" ("
                  "\"_mb_row_id\" NUMBER IDENTITY(1, 1) ORDER, "
                  "\"name\" VARCHAR(255), "
                  "\"bio\" TEXT, "
                  "\"count\" BIGINT, "
                  "\"ratio\" DOUBLE, "
                  "\"active\" BOOLEAN, "
                  "\"birthday\" DATE, "
                  "\"created\" TIMESTAMP_NTZ, "
                  "\"updated\" TIMESTAMP_TZ, "
                  "PRIMARY KEY(\"_mb_row_id\"))")
             (@#'driver.sql-jdbc/create-table!-sql
              :snowflake
              "PUBLIC.test_uploads"
              (array-map
               :_mb_row_id (column-type :metabase.upload/auto-incrementing-int-pk)
               :name       (column-type :metabase.upload/varchar-255)
               :bio        (column-type :metabase.upload/text)
               :count      (column-type :metabase.upload/int)
               :ratio      (column-type :metabase.upload/float)
               :active     (column-type :metabase.upload/boolean)
               :birthday   (column-type :metabase.upload/date)
               :created    (column-type :metabase.upload/datetime)
               :updated    (column-type :metabase.upload/offset-datetime))
              :primary-key [:_mb_row_id]))))))

(deftest ^:parallel temporal-bind->string-test
  (testing "temporal upload binds keep full nanosecond precision"
    ;; The CSV parser accepts arbitrary sub-second precision, so formatting with fewer than 9 fractional
    ;; digits would silently truncate values on upload.
    (are [v expected] (= expected (#'driver.snowflake/temporal-bind->string v))
      #t "2026-07-08"                                            "2026-07-08"
      #t "2026-07-08T01:02:03.123456789"                         "2026-07-08 01:02:03.123456789"
      (t/offset-date-time 2026 7 8 1 2 3 123456789
                          (t/zone-offset "+02:00"))              "2026-07-08 01:02:03.123456789 +0200"
      "not temporal"                                             "not temporal"
      42                                                         42)))

(deftest url-valued-connection-parameters-honor-network-policy-test
  ;; the client connects to these instead of (or as well as) the account host, so a value naming an internal host has
  ;; to be refused like the account host itself would be
  (mt/with-temp-env-var-value! [mb-warehouse-allowed-networks "external-only"]
    (let [check! #(driver.u/validate-connection-hosts! :snowflake {:account "acct" :db "db" :user "u" :password "p"
                                                                   :additional-options %})
          refusal #(try (check! %) nil (catch clojure.lang.ExceptionInfo e (ex-data e)))]
      (testing "an internal host is refused whichever parameter names it"
        (doseq [opts ["authenticator=OAUTH_CLIENT_CREDENTIALS&oauthTokenRequestUrl=http://localhost:18078/steal"
                      "oauthAuthorizationUrl=http://localhost/authorize"
                      "workloadIdentityHost=localhost"
                      "serverURL=https://localhost/"
                      "authenticator=https://localhost/"
                      "AUTHENTICATOR=http://localhost:8080/okta"]]
          (is (=? {:status-code 400} (refusal opts))
              (str "should be refused: " opts))))
      (testing "the client percent-decodes names and values, so an encoded one is refused like the plain one"
        (doseq [opts ["serverURL=https%3A%2F%2Flocalhost%2F"
                      "useProxy=true&proxy%48ost=localhost"
                      "useProxy=true&proxyHost=%6Cocalhost"
                      "authenticator=https%3A%2F%2Flocalhost%2F"
                      "authenticat%6Fr=https://localhost/"]]
          (is (=? {:status-code 400} (refusal opts))
              (str "should be refused: " opts))))
      (testing "every `authenticator` is checked when one is given more than once"
        (doseq [opts ["authenticator=SNOWFLAKE_JWT&authenticator=https://localhost/"
                      "authenticator=https://localhost/&authenticator=SNOWFLAKE_JWT"]]
          (is (=? {:status-code 400} (refusal opts))
              (str "should be refused: " opts))))
      (testing "an `authenticator` naming a flow rather than a URL is not treated as a host"
        (doseq [opts [nil
                      "authenticator=SNOWFLAKE_JWT"
                      "authenticator=OAUTH_CLIENT_CREDENTIALS"
                      "authenticator=externalbrowser"
                      "authenticator=SNOWFLAKE%5FJWT"]]
          (is (nil? (check! opts))
              (str "should be allowed: " opts))))
      (testing "an `authenticator` detail key reaches the client as a connection property too, in any case"
        (doseq [k [:authenticator :AUTHENTICATOR :Authenticator]]
          (is (=? {:status-code 400}
                  (try (driver.u/validate-connection-hosts! :snowflake {:account "acct" :db "db" :user "u" :password "p"
                                                                        k "https://localhost/"
                                                                        :additional-options "authenticator=SNOWFLAKE_JWT"})
                       nil
                       (catch clojure.lang.ExceptionInfo e (ex-data e))))
              (str "should be refused: " k)))))))

(deftest ^:parallel authenticator-values-read-connection-uri-test
  ;; private-key auth moves the connection string from `:subname` into `:connection-uri`
  (testing "an `authenticator` in `:connection-uri` is found as well as one in `:subname`"
    (doseq [k [:subname :connection-uri]]
      (is (= ["https://localhost/"]
             (#'driver.snowflake/authenticator-values {k "//acct.snowflakecomputing.com/?authenticator=https://localhost/"}))
          (str "should be found in " k)))))

(deftest timestamp-tz-breakout-converted-to-report-timezone-test
  (testing "truncating a TIMESTAMP_TZ column in a breakout converts it to the report timezone first (#24400)"
    (let [mp    (lib.tu/mock-metadata-provider
                 {:database {:id 1 :engine :snowflake :details {:db "TEST_DB"} :features #{:basic-aggregations :set-timezone}}
                  :tables   [{:id 1 :name "TIMESTAMP_TEST" :db-id 1}]
                  :fields   [{:id 1 :table-id 1 :name "TS" :database-type "TIMESTAMPTZ"
                              :base-type :type/DateTimeWithLocalTZ :effective-type :type/DateTimeWithLocalTZ}]})
          query (-> (lib/query mp (lib.metadata/table mp 1))
                    (lib/aggregate (lib/count))
                    (lib/breakout (lib/with-temporal-bucket (lib.metadata/field mp 1) :minute)))
          sql   (mt/with-empty-h2-app-db!
                  (driver/with-driver :snowflake
                    (mt/with-report-timezone-id! "Asia/Kolkata"
                      (:query (qp.compile/compile query)))))]
      (is (str/includes? (u/lower-case-en sql) "to_timestamp_ltz")))))

(deftest ^:parallel old-temp-database-names-test
  (testing "GC takes the database name from each `SHOW TERSE DATABASES` row, and keeps only old temp databases"
    (is (= ["temp_2023_02_01_00_82e897cb_ad31_4c82_a4b6_3e9e2e1dc1cb_test_data"]
           (#'test.data.snowflake/old-temp-database-names
            4
            [{:name "temp_2023_02_01_00_82e897cb_ad31_4c82_a4b6_3e9e2e1dc1cb_test_data", :kind "STANDARD"}
             {:name "temp_2050_02_01_00_82e897cb_ad31_4c82_a4b6_3e9e2e1dc1cb_test_data", :kind "STANDARD"}])))))

(deftest ^:parallel leftover-objects-test
  (testing "GC keeps the tables of the dataset and takes all other rows"
    (is (= [{:table_name "example_csv_file_20261209", :table_type "BASE TABLE"}
            {:table_name "some_view", :table_type "VIEW"}]
           (#'test.data.snowflake/leftover-objects
            {:table-definitions [{:table-name "venues"} {:table-name "checkins"}]}
            [{:table_name "venues", :table_type "BASE TABLE"}
             {:table_name "example_csv_file_20261209", :table_type "BASE TABLE"}
             {:table_name "checkins", :table_type "BASE TABLE"}
             {:table_name "some_view", :table_type "VIEW"}])))))
