(ns metabase.driver.databricks
  (:refer-clojure :exclude [not-empty])
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [honey.sql :as sql]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.hive-like :as driver.hive-like]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.execute.legacy-impl :as sql-jdbc.legacy]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.describe-database :as sql-jdbc.describe-database]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.performance :refer [not-empty]]
   [ring.util.codec :as codec])
  (:import
   (java.sql
    Connection
    PreparedStatement
    ResultSet
    ResultSetMetaData
    Statement
    Types)
   (java.time
    LocalDate
    LocalDateTime
    LocalTime
    OffsetDateTime
    OffsetTime
    ZonedDateTime)))

(set! *warn-on-reflection* true)

(driver/register! :databricks, :parent :hive-like)

(defmethod driver/host-carrying-parameters :databricks
  [_driver]
  ["ProxyHost" "CFProxyHost" "OAuth2ConnAuthAuthorizeEndpoint" "OAuth2ConnAuthTokenEndpoint"
   "OAuth2AuthorizationEndPoint" "OAuth2TokenEndpoint" "OAuthDiscoveryURL" "OIDCDiscoveryEndpoint"])

(defmethod driver/non-host-parameters :databricks
  [_driver]
  ["ProxyPort" "CFProxyPort" "UseProxy" "UseCFProxy" "UseSystemProxy" "ProxyIgnoreList" "OAuth2RedirectUrlPort"
   "EnableOIDCDiscovery" "OAuthDiscoveryMode"])

(doseq [[feature supported?] {:basic-aggregations               true
                              :binning                          true
                              :database-routing                 true
                              :describe-fields                  true
                              :expression-aggregations          true
                              :expression-literals              true
                              :expressions                      true
                              :multi-level-schema               true
                              :native-parameters                true
                              :nested-queries                   true
                              :percentile-aggregations/discrete true
                              :set-timezone                     true
                              :stage-ctes                       true
                              :standard-deviation-aggregations  true
                              :test/jvm-timezone-setting        false}]
  (defmethod driver/database-supports? [:databricks feature] [_driver _feature _db] supported?))

(defmethod sql-jdbc.sync/database-type->base-type :databricks
  [driver database-type]
  (condp re-matches (u/lower-case-en (name database-type))
    #"timestamp" :type/DateTimeWithLocalTZ
    #"timestamp_ntz" :type/DateTime
    ((get-method sql-jdbc.sync/database-type->base-type :hive-like)
     driver database-type)))

(defmethod driver/disallowed-connection-parameters :databricks
  [driver]
  (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver)
        [;; Lets volume `PUT` and `GET` read and write local files
         "VolumeOperationAllowedLocalPaths"
         ;; Older spelling of `VolumeOperationAllowedLocalPaths`, which the client still honors
         "StagingAllowedLocalPaths"
         ;; Reads Google credentials from a local file
         "GoogleCredentialsFile"
         ;; Reads a private key from a local file
         "Auth_JWT_Key_File"
         ;; Writes the driver log to a chosen local directory
         "LogPath"]))

(defn- catalog-present?
  [jdbc-spec catalog]
  (let [sql "select 0 from `system`.`information_schema`.`catalogs` where catalog_name = ?"]
    (= 1 (count (jdbc/query jdbc-spec [sql catalog])))))

(defmethod driver/can-connect? :databricks
  [driver details]
  (driver/validate-db-details! driver details)
  (sql-jdbc.conn/with-connection-spec-for-testing-connection [jdbc-spec [driver details]]
    (and (catalog-present? jdbc-spec (:catalog details))
         (sql-jdbc.conn/can-connect-with-spec? jdbc-spec))))

(defmethod driver/adjust-schema-qualification :databricks
  [_driver database schema]
  (let [details      (driver.conn/effective-details database)
        multi-level? (:multi-level-schema details)
        catalog      (:catalog details)
        prefix       (str catalog ".")]
    (cond
      (and multi-level? (not (str/includes? schema ".")))
      (str prefix schema)

      (and (not multi-level?) (str/starts-with? schema prefix))
      (subs schema (count prefix))

      :else
      schema)))

(defn- split-catalog+schema
  [schema]
  (str/split schema #"\."))

(defmethod sql.qp/->honeysql [:databricks ::h2x/identifier]
  [_driver [tag identifier-type components :as _identifier]]
  (let [components (if (or (and (= identifier-type :table)
                                (>= (count components) 2))
                           (and (= identifier-type :field)
                                (>= (count components) 3)))
                     ;; period is an illegal character for identifiers in databricks so if it's present we can split and
                     ;; quote safely. docs.databricks.com/aws/en/sql/language-manual/sql-ref-names
                     (let [first-split (split-catalog+schema (first components))]
                       (into first-split (rest components)))
                     components)]
    (sql.qp/->honeysql :hive-like [tag identifier-type components])))

(defn- get-tables-sql
  [driver {:keys [catalog multi-level-schema]}]
  (assert (string? (not-empty catalog)))
  (sql/format {:select [[:t.table_name :name]
                        (if multi-level-schema
                          [[:concat :t.table_catalog [:inline "."] :t.table_schema] :schema]
                          [:t.table_schema :schema])
                        [:t.comment :description]]
               :from [[:system.information_schema.tables :t]]
               :where [:and
                       (when-not multi-level-schema [:= :t.table_catalog catalog])
                       [:<> :t.table_schema [:inline "information_schema"]]
                       [:not [:startswith :t.table_catalog [:inline "__databricks"]]]]}
              :dialect (sql.qp/quote-style driver)))

(defmethod driver/describe-database* :databricks
  [driver database]
  {:tables
   (reify clojure.lang.IReduceInit
     (reduce [_this rf init]
       (try
         (let [[inclusion-patterns
                exclusion-patterns] (driver.s/db-details->schema-filter-patterns database)
               included? (fn [schema]
                           (sql-jdbc.describe-database/include-schema-logging-exclusion inclusion-patterns exclusion-patterns schema))]
           (reduce rf init
                   (eduction
                    (filter (comp included? :schema))
                    (sql-jdbc.execute/reducible-query database (get-tables-sql driver (driver.conn/effective-details database))))))
         (catch Throwable e
           (throw (ex-info (format "Error in %s describe-database: %s" driver (ex-message e))
                           {}
                           e))))))})

(defn- schema-names-filter [schema-names multi-level-schema catalog-column schema-column]
  (when schema-names
    (if multi-level-schema
      ;; Use OR / AND because they are faster than IN for tuples on Databricks
      (into [:or]
            (map (fn [schema-name]
                   (let [[catalog schema] (split-catalog+schema schema-name)]
                     [:and [:= catalog-column catalog] [:= schema-column schema]])))
            schema-names)
      [:in schema-column schema-names])))

(defmethod sql-jdbc.sync/describe-fields-sql :databricks
  [driver & {:keys [schema-names table-names] {:keys [catalog multi-level-schema]} :details}]
  (assert (string? (not-empty catalog)) "`catalog` is required for sync.")
  (sql/format {:select [[:c.column_name :name]
                        [:c.full_data_type :database-type]
                        [:c.ordinal_position :database-position]
                        (if multi-level-schema
                          [[:concat :c.table_catalog [:inline "."] :c.table_schema] :table-schema]
                          [:c.table_schema :table-schema])
                        [:c.table_name :table-name]
                        [[:case [:= :cs.constraint_type [:inline "PRIMARY KEY"]] true :else false] :pk?]
                        [[:case [:not= :c.comment [:inline ""]] :c.comment :else nil] :field-comment]]
               :from [[:system.information_schema.columns :c]]
               ;; Following links contains contains diagram of `information_schema`:
               ;; https://docs.databricks.com/en/sql/language-manual/sql-ref-information-schema.html
               :left-join [[{:select   [[:tc.table_catalog :table_catalog]
                                        [:tc.table_schema :table_schema]
                                        [:tc.table_name :table_name]
                                        [:ccu.column_name :column_name]
                                        [:tc.constraint_type :constraint_type]]
                             :from     [[:system.information_schema.table_constraints :tc]]
                             :join     [[:system.information_schema.constraint_column_usage :ccu]
                                        [:and
                                         [:= :tc.constraint_catalog :ccu.constraint_catalog]
                                         [:= :tc.constraint_schema :ccu.constraint_schema]
                                         [:= :tc.constraint_name :ccu.constraint_name]]]
                             :where [:= :tc.constraint_type [:inline "PRIMARY KEY"]]
                             ;; In case on pk constraint is used by multiple columns this query would return duplicate
                             ;; rows. Group by ensures all rows are distinct. This may not be necessary, but rather
                             ;; safe than sorry.
                             :group-by [:tc.table_catalog
                                        :tc.table_schema
                                        :tc.table_name
                                        :ccu.column_name
                                        :tc.constraint_type]}
                            :cs]
                           [:and
                            [:= :c.table_catalog :cs.table_catalog]
                            [:= :c.table_schema :cs.table_schema]
                            [:= :c.table_name :cs.table_name]
                            [:= :c.column_name :cs.column_name]]]
               :where [:and
                       (when-not multi-level-schema [:= :c.table_catalog catalog])
                       [:not [:startswith :c.table_catalog [:inline "__databricks"]]]
                       [:not [:in :c.table_schema [[:inline "information_schema"]]]]
                       (schema-names-filter schema-names multi-level-schema :c.table_catalog :c.table_schema)
                       (when table-names [:in :c.table_name table-names])]
               :order-by [:table-schema :table-name :database-position]}
              :dialect (sql.qp/quote-style driver)))

(defmethod sql-jdbc.sync/describe-fks-sql :databricks
  [driver & {:keys [schema-names table-names] {:keys [catalog multi-level-schema]} :details}]
  (assert (string? (not-empty catalog)) "`catalog` is required for sync.")
  (sql/format {:select
               [(if multi-level-schema
                  [[:concat :fk_kcu.table_catalog [:inline "."] :fk_kcu.table_schema] "fk-table-schema"]
                  [:fk_kcu.table_schema "fk-table-schema"])
                [:fk_kcu.table_name "fk-table-name"]
                [:fk_kcu.column_name "fk-column-name"]
                (if multi-level-schema
                  [[:concat :pk_kcu.table_catalog [:inline "."] :pk_kcu.table_schema] "pk-table-schema"]
                  [:pk_kcu.table_schema "pk-table-schema"])
                [:pk_kcu.table_name "pk-table-name"]
                [:pk_kcu.column_name "pk-column-name"]]
               :from [[:system.information_schema.key_column_usage :fk_kcu]]
               :join [[:system.information_schema.referential_constraints :rc]
                      [:and
                       [:= :fk_kcu.constraint_catalog :rc.constraint_catalog]
                       [:= :fk_kcu.constraint_schema :rc.constraint_schema]
                       [:= :fk_kcu.constraint_name :rc.constraint_name]]
                      [:system.information_schema.key_column_usage :pk_kcu]
                      [[:and
                        [:= :pk_kcu.constraint_catalog :rc.unique_constraint_catalog]
                        [:= :pk_kcu.constraint_schema :rc.unique_constraint_schema]
                        [:= :pk_kcu.constraint_name :rc.unique_constraint_name]]]]
               :where [:and
                       (when-not multi-level-schema [:= :fk_kcu.table_catalog [:inline catalog]])
                       [:not [:startswith :fk_kcu.table_catalog [:inline "__databricks"]]]
                       [:not [:in :fk_kcu.table_schema ["information_schema"]]]
                       (schema-names-filter schema-names multi-level-schema :fk_kcu.table_catalog :fk_kcu.table_schema)
                       (when table-names [:in :fk_kcu.table_name table-names])]
               :order-by [:fk-table-schema :fk-table-name]}
              :dialect (sql.qp/quote-style driver)))

(defmethod sql-jdbc.execute/set-timezone-sql :databricks
  [_driver]
  "SET TIME ZONE %s;")

(defmethod driver/db-default-timezone :databricks
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^Connection conn]
     (with-open [stmt (.prepareStatement conn "select current_timezone()")
                 rset (.executeQuery stmt)]
       (when (.next rset)
         (.getString rset 1))))))

(defn- preprocess-additional-options
  [additional-options]
  (when (string? (not-empty additional-options))
    (str/replace-first additional-options #"^(?!;)" ";")))

(defn- infer-auth-mode
  [{:keys [auth-mode use-m2m]}]
  (or auth-mode
      (if use-m2m "m2m" "pat")))

(defn- normalize-details [details]
  (when details
    (cond-> details
      (not (contains? details :auth-mode))
      (assoc :auth-mode (infer-auth-mode details)))))

(defmethod driver/normalize-db-details :databricks
  [_driver database]
  (-> database
      (m/update-existing :details normalize-details)
      (m/update-existing :write_data_details normalize-details)))

(defmethod driver/db-details-to-test-and-migrate :databricks
  [_driver {:keys [auth-mode] :as details}]
  (when (nil? auth-mode)
    [(assoc details :auth-mode (infer-auth-mode details))]))

(def ^:private hosted-allowed-wif-providers
  ;; OIDC is the only WIF mode on Metabase Cloud where the identity is admin-supplied. AWS/AZURE
  ;; pull an attestation from the Metabase Cloud host, which would authenticate as Metabase Cloud.
  #{"OIDC"})

(defn- wif-jdbc-properties
  [{:keys [wif-provider wif-token wif-token-file-path wif-client-id wif-audience]}]
  (when (and (driver-api/is-hosted?)
             (not (contains? hosted-allowed-wif-providers wif-provider)))
    (throw (ex-info (tru (str "Workload identity federation with the {0} provider is not available "
                              "on Metabase Cloud. Use OIDC with an explicit token.")
                         wif-provider)
                    {:wif-provider wif-provider})))
  (let [token     (case wif-provider
                    "OIDC" (cond
                             (not (str/blank? wif-token-file-path))
                             (str/trim (slurp (driver-api/ensure-readable-path! wif-token-file-path)))

                             (not (str/blank? wif-token))
                             wif-token)
                    "GCP"  (driver.u/wif-ambient-token-http wif-provider wif-audience)
                    (throw (ex-info (format "Unsupported WIF provider: %s" (pr-str wif-provider))
                                    {:wif-provider wif-provider})))
        expiry-ms (u/ignore-exceptions (some-> token driver.u/jwt-expiry-ms))]
    (cond-> {:AuthMech         11
             :Auth_Flow        0
             :Auth_AccessToken token}
      (not (str/blank? wif-client-id)) (assoc :Identity_Federation_Client_Id wif-client-id)
      expiry-ms                        (assoc :password-expiry-timestamp expiry-ms))))

(defn- use-thrift-client
  "The `UseThriftClient` value in `additional-options`, or 0."
  [additional-options]
  (or (some->> additional-options
               (re-find #"(?:^|;)UseThriftClient=(\d+)")
               second
               parse-long)
      0))

(defmethod sql-jdbc.conn/connection-details->spec :databricks
  [_driver {:keys [catalog host http-path token client-id oauth-secret log-level additional-options]
            :as details}]
  (assert (string? (not-empty catalog)) "Catalog is mandatory.")
  (let [base-spec
        {:classname      "com.databricks.client.jdbc.Driver"
         :subprotocol    "databricks"
         :subname        (str "//" host ":443/"
                              ";ConnCatalog=" (codec/url-encode catalog)
                              (preprocess-additional-options additional-options))
         :transportMode  "http"
         :ssl            1
         :HttpPath       http-path
         :UserAgentEntry (format "Metabase/%s" (:tag driver-api/mb-version-info))
         :UseNativeQuery 1
         :UseThriftClient (use-thrift-client additional-options)}]
    (merge base-spec
           (when log-level
             {:LogLevel log-level})
           (case (infer-auth-mode details)
             "wif" (wif-jdbc-properties details)
             "m2m" {:AuthMech        11
                    :Auth_Flow       1
                    :OAuth2ClientId  client-id
                    :OAuth2Secret    oauth-secret}
             "pat" {:AuthMech 3
                    :uid      "token"
                    :pwd      token}))))

(defmethod sql.qp/quote-style :databricks
  [_driver]
  :mysql)

(defmethod sql.qp/date [:databricks :day-of-week] [driver _ expr]
  (sql.qp/adjust-day-of-week driver [:dayofweek (h2x/->timestamp expr)]))

(defmethod driver/db-start-of-week :databricks
  [_]
  :sunday)

(defmethod sql.qp/date [:databricks :week]
  [driver _unit expr]
  (let [week-extract-fn (fn [expr]
                          (-> [:date_sub
                               (h2x/+ (h2x/->timestamp expr)
                                      [::driver.hive-like/interval 1 :day])
                               [:dayofweek (h2x/->timestamp expr)]]
                              (h2x/with-database-type-info "timestamp")))]
    (sql.qp/adjust-start-of-week driver week-extract-fn expr)))

(defmethod sql-jdbc.execute/do-with-connection-with-options :databricks
  [driver db-or-id-or-spec options f]
  (sql-jdbc.execute/do-with-resolved-connection
   driver
   db-or-id-or-spec
   options
   (fn [^Connection conn]
     (let [read-only? (.isReadOnly conn)]
       (try
         (.setReadOnly conn false)
         ;; Method is re-implemented because `legacy_time_parser_policy` has to be set to pass the test suite.
         ;; https://docs.databricks.com/en/sql/language-manual/parameters/legacy_time_parser_policy.html
         (with-open [^Statement stmt (.createStatement conn)]
           (.execute stmt "set legacy_time_parser_policy = legacy"))
         (finally
           (.setReadOnly conn read-only?))))
     (sql-jdbc.execute/set-default-connection-options! driver db-or-id-or-spec conn options)
     (f conn))))

(defmethod sql.qp/datetime-diff [:databricks :second]
  [_driver _unit x y]
  [:-
   [:unix_timestamp y (if (instance? LocalDate y)
                        (h2x/literal "yyyy-MM-dd")
                        (h2x/literal "yyyy-MM-dd HH:mm:ss"))]
   [:unix_timestamp x (if (instance? LocalDate x)
                        (h2x/literal "yyyy-MM-dd")
                        (h2x/literal "yyyy-MM-dd HH:mm:ss"))]])

(def ^:private timestamp-database-type-names #{"TIMESTAMP" "TIMESTAMP_NTZ"})

;; Both timestamp types, TIMESTAMP and TIMESTAMP_NTZ, are returned in `Types/TIMESTAMP` sql type. TIMESTAMP is wall
;; clock with date in session timezone. Hence the following implementation adds the results timezone in LocalDateTime
;; gathered from JDBC driver and then adjusts the value to ZULU. Presentation tweaks (ie. changing to report for users'
;; pleasure) are done in `wrap-value-literals` middleware.
(defmethod sql-jdbc.execute/read-column-thunk [:databricks java.sql.Types/TIMESTAMP]
  [_driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  ;; TIMESTAMP is returned also for TIMESTAMP_NTZ type!!! Hence only true branch is hit until this is fixed upstream.
  (let [database-type-name (.getColumnTypeName rsmeta i)]
    (assert (timestamp-database-type-names database-type-name))
    (if (= "TIMESTAMP" database-type-name)
      (fn []
        (assert (some? (driver-api/results-timezone-id)))
        (when-let [t (.getTimestamp rs i)]
          (t/with-offset-same-instant
            (t/offset-date-time
             (t/zoned-date-time (t/local-date-time t)
                                (t/zone-id (driver-api/results-timezone-id))))
            (t/zone-id "Z"))))
      (fn []
        (when-let [t (.getTimestamp rs i)]
          (t/local-date-time t))))))

(defn- date-time->results-local-date-time
  "For datetime types with zone info generate LocalDateTime as in that zone. Databricks java driver does not support
  setting OffsetDateTime or ZonedDateTime parameters. It uses parameters as in session timezone. Hence, this function
  shifts LocalDateTime so wall clock corresponds to Databricks' timezone."
  [dt]
  (if (instance? LocalDateTime dt)
    dt
    (let [tz-str      (try (driver-api/results-timezone-id)
                           (catch Throwable _
                             (log/trace "Failed to get `results-timezone-id`. Using system timezone.")
                             (driver-api/system-timezone-id)))
          adjusted-dt (t/with-zone-same-instant (t/zoned-date-time dt) (t/zone-id tz-str))]
      (t/local-date-time adjusted-dt))))

(defn- set-parameter-to-local-date-time
  [driver prepared-statement index object]
  ((get-method sql-jdbc.execute/set-parameter [::sql-jdbc.legacy/use-legacy-classes-for-read-and-set LocalDateTime])
   driver prepared-statement index (date-time->results-local-date-time object)))

(defmethod sql-jdbc.execute/set-parameter [:databricks OffsetDateTime]
  [driver prepared-statement index object]
  (set-parameter-to-local-date-time driver prepared-statement index object))

(defmethod sql-jdbc.execute/set-parameter [:databricks ZonedDateTime]
  [driver prepared-statement index object]
  (set-parameter-to-local-date-time driver prepared-statement index object))

;;
;; `set-parameter` is implemented also for LocalTime and OffsetTime, even though Databricks does not support time types.
;; It enables creation of `attempted-murders` dataset, hence making the driver compatible with more of existing tests.
;;

(defmethod sql-jdbc.execute/set-parameter [:databricks LocalTime]
  [driver prepared-statement index object]
  (set-parameter-to-local-date-time driver prepared-statement index
                                    (t/local-date-time (t/local-date 1970 1 1) object)))

(defmethod sql-jdbc.execute/set-parameter [:databricks OffsetTime]
  [driver prepared-statement index object]
  (set-parameter-to-local-date-time driver prepared-statement index
                                    (t/local-date-time (t/local-date 1970 1 1) object)))

(defmethod sql-jdbc.execute/set-parameter [:databricks (Class/forName "[B")]
  [_driver ^PreparedStatement _prepared-statement ^Integer _index _object]
  (throw (ex-info "Databricks driver cannot ingest byte array." {}))
  ;; I really did try all of these options. Databricks team says we need to use the OSS version. See
  ;; https://metaboat.slack.com/archives/C07L35T7UFQ/p1750703587969479

  ;; .setBytes() with raw byte array
  ;; Fails with
  ;; HIVE_PARAMETER_QUERY_DATA_TYPE_ERR_NON_SUPPORT_DATA_TYPE
  #_(.setBytes prepared-statement index object)

  ;; byte array as object
  ;; Ingests toString of reference and tests fail with
  ;; [CANNOT_PARSE_TIMESTAMP] Unparseable date: "[B@3b56756d".
  #_(.setObject prepared-statement index object)

  ;; byte array as object with jdbc type BINARY
  ;; Ingests toString of reference and tests fail with
  ;; [CANNOT_PARSE_TIMESTAMP] Unparseable date: "[B@3b56756d".
  #_(.setObject prepared-statement index object Types/BINARY)

  ;; byte array as object with jdbc type BINARY
  ;; Fails with
  ;; HIVE_PARAMETER_QUERY_DATA_TYPE_ERR_NON_SUPPORT_DATA_TYPE
  #_(.setObject prepared-statement index object Types/VARBINARY)

  ;; Array of Bytes with jdbc type ARRAY
  ;; Fails with
  ;; [Databricks][JDBC](11500) Given type does not match given object: [Ljava.lang.Byte;@1e1ac2b6.
  #_(.setObject prepared-statement index (into-array Byte (map #(Byte/valueOf %) object)) Types/ARRAY)

  ;; Array of Bytes with jdbc type BINARY
  ;; Fails with
  ;; [Databricks][JDBC](11500) Given type does not match given object: [Ljava.lang.Byte;@1e1ac2b6.
  #_(.setObject prepared-statement index (into-array Byte (map #(Byte/valueOf %) object)) Types/BINARY)

  ;; Array of Bytes with jdbc type BINARY
  ;; Fails with
  ;; [Databricks][JDBC](11500) Given type does not match given object: [Ljava.lang.Byte;@1e1ac2b6.
  #_(.setObject prepared-statement index (into-array Byte (map #(Byte/valueOf %) object)) Types/VARBINARY)

  ;; Array of Bytes with no jdbc type
  ;; Fails with
  ;; HIVE_PARAMETER_QUERY_DATA_TYPE_ERR_NON_SUPPORT_DATA_TYPE
  #_(.setObject prepared-statement index (into-array Byte (map #(Byte/valueOf %) object)))

  ;; .setArray with array of Bytes with jdbc type "BINARY"
  ;; Fails with
  ;; [Databricks][JDSI](20300) Data type not supported: BINARY ({1})
  #_(let [connection (.getConnection prepared-statement)]
      (.setArray prepared-statement index
                 (.createArrayOf connection "BINARY"
                                 (into-array Byte (map #(Byte/valueOf %) object)))))

  ;; .setArray with array of Bytes with jdbc type "VARBINARY"
  ;; Fails with
  ;; Array is not valid
  #_(let [connection (.getConnection prepared-statement)]
      (.setArray prepared-statement index
                 (.createArrayOf connection "VARBINARY"
                                 (into-array Byte (map #(Byte/valueOf %) object)))))

  ;; .setArray with array of Bytes with jdbc type "ARRAY"
  ;; Fails with
  ;; [Databricks][JDSI](20300) Data type not supported: ARRAY ({1})
  #_(let [connection (.getConnection prepared-statement)]
      (.setArray prepared-statement index
                 (.createArrayOf connection "ARRAY"
                                 (into-array Byte (map #(Byte/valueOf %) object)))))

  ;; .setArray with array of Bytes with jdbc type "ARRAY<BINARY>"
  ;; Ingest "succeeds" but there are no rows in the table
  #_(let [connection (.getConnection prepared-statement)]
      (.setArray prepared-statement index
                 (.createArrayOf connection "ARRAY<BINARY>"
                                 (into-array Byte (map #(Byte/valueOf %) object)))))

  ;; Hex string
  ;; Fails with:
  ;; [Databricks][JDBC](11500) Given type does not match given object: 3230313930343231313634333030.
  #_(.setObject prepared-statement index (codecs/bytes->hex object) Types/BINARY)

  ;; base64 string
  ;; Fails with:
  ;; [Databricks][JDBC](11500) Given type does not match given object: MjAxOTA0MjExNjQzMDA=.
  #_(.setObject prepared-statement index (codecs/bytes->b64-str object) Types/BINARY))

(defmethod sql.qp/->integer :databricks
  [driver value]
  (sql.qp/->integer-with-round driver value))

(defmethod sql.qp/->honeysql [:databricks ::sql.qp/cast-to-text]
  [driver [_ _opts expr]]
  (sql.qp/->honeysql driver [::sql.qp/cast {} expr "string"]))

;; `:hive-like` compiles percentiles to `percentile(x, p)`, which interpolates. Databricks Runtime 11.3+ also has the
;; SQL-standard `percentile_disc`, which returns an actual value from the column. It returns that value as a DOUBLE,
;; whatever the type of the column, so a BIGINT above 2^53 or a DECIMAL with more than about 15 significant digits
;; comes back rounded.
(defmethod sql.qp/->honeysql [:databricks :percentile]
  [driver [_ _opts field p :as clause]]
  (case (lib/percentile-type clause)
    :discrete   [::h2x/percentile-disc (sql.qp/->honeysql driver field) (sql.qp/->honeysql driver p)]
    :continuous ((get-method sql.qp/->honeysql [:hive-like :percentile]) driver clause)))

(defmethod sql.qp/->honeysql [:databricks :median]
  [driver [_ opts field :as clause]]
  (case (lib/percentile-type clause)
    :discrete   (sql.qp/->honeysql driver [:percentile opts field 0.5])
    :continuous ((get-method sql.qp/->honeysql [:hive-like :median]) driver clause)))

(defmethod sql-jdbc/impl-table-known-to-not-exist? :databricks
  [_ e]
  (= (sql-jdbc/get-sql-state e) "42P01"))

(defmethod sql-jdbc.execute/read-column-thunk [:databricks Types/ARRAY]
  [_driver ^java.sql.ResultSet rs _rsmeta ^Integer i]
  ;; This differs from the sql-jdbc implementation due to a change in
  ;; Databricks' JDBC driver from 2.7.3 to 3.0.1. It returns the type
  ;; of an array column as Types/ARRAY now, but the object is a
  ;; java.lang.String, so we can't call .getArray on it and instead
  ;; should return it as is.
  (fn [] (.getObject rs i)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- format-databricks-schema
  [multi-level? table-catalog table-schema]
  (if (and multi-level? (not (str/blank? table-catalog)) (not (str/blank? table-schema)))
    (str table-catalog "." table-schema)
    (not-empty table-schema)))

(defn databricks-stats-rows->entries
  "Pure helper converting Databricks `system.information_schema.columns` and `tables` rows into Stage 1B `:tables` and
  `:columns` entries."
  [multi-level? table-rows column-rows]
  {:tables  (->> table-rows
                 (keep (fn [{:keys [table_catalog table_schema table_name table_type data_source_format]}]
                         (when (and (not (str/blank? table_name))
                                    (or (not (str/blank? table_type))
                                        (not (str/blank? data_source_format))))
                           {:table-schema (format-databricks-schema multi-level? table_catalog table_schema)
                            :table-name   table_name
                            :table-stats  (cond-> {}
                                            (not (str/blank? table_type))         (assoc :unity_table_type table_type)
                                            (not (str/blank? data_source_format)) (assoc :data_source_format data_source_format))})))
                 vec)
   :columns (->> column-rows
                 (keep (fn [{:keys [table_catalog table_schema table_name column_name column_default]}]
                         (when (and (not (str/blank? table_name))
                                    (not (str/blank? column_name))
                                    (not (str/blank? column_default)))
                           {:table-schema       (format-databricks-schema multi-level? table_catalog table_schema)
                            :table-name         table_name
                            :column-name        column_name
                            :default-expression (str/trim column_default)})))
                 vec)})

(defmethod driver/describe-column-stats :databricks
  [driver database & {:keys [schema-names table-names]}]
  (let [{:keys [catalog multi-level-schema]} (driver.conn/effective-details database)
        multi-level? (boolean multi-level-schema)
        schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))
        allow-entry? (fn [{:keys [table-schema table-name]}]
                       (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                            (or (nil? table-allow) (contains? table-allow table-name))))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [cat-filter (if multi-level?
                          " AND NOT STARTSWITH(table_catalog, '__databricks')"
                          " AND table_catalog = ?")
             params     (if multi-level? [] [catalog])
             tbl-res    (driver.s/collect-capability
                         "system.information_schema.tables"
                         #(jdbc/query
                           {:connection conn}
                           (into [(str "SELECT table_catalog, table_schema, table_name, table_type, data_source_format"
                                       " FROM `system`.`information_schema`.`tables`"
                                       " WHERE table_schema <> 'information_schema'"
                                       cat-filter)]
                                 params)))
             col-res    (driver.s/collect-capability
                         "system.information_schema.columns"
                         #(jdbc/query
                           {:connection conn}
                           (into [(str "SELECT table_catalog, table_schema, table_name, column_name, column_default"
                                       " FROM `system`.`information_schema`.`columns`"
                                       " WHERE table_schema <> 'information_schema' AND column_default IS NOT NULL"
                                       cat-filter)]
                                 params)))
             {:keys [tables columns]} (databricks-stats-rows->entries multi-level? (:rows tbl-res) (:rows col-res))]
         {:capabilities {"unity_tables"    (:capability tbl-res)
                         "column_defaults" (:capability col-res)}
          :tables       (filterv allow-entry? tables)
          :columns      (filterv allow-entry? columns)})))))

(defn- parse-databricks-full-table-name
  [target-catalog multi-level? raw-full-name]
  (when (and (string? raw-full-name) (not (str/blank? raw-full-name)))
    (let [parts (->> (str/split raw-full-name #"\.")
                     (map #(str/replace (str/trim %) #"^`+|`+$" ""))
                     vec)]
      (when (= 3 (count parts))
        (let [[cat sch tbl] parts]
          (when (or multi-level?
                    (str/blank? target-catalog)
                    (= (u/lower-case-en target-catalog) (u/lower-case-en cat)))
            [(format-databricks-schema multi-level? cat sch) tbl]))))))

(defn databricks-lineage-and-history-rows->entries
  "Pure helper converting Databricks `system.access.table_lineage` and `system.query.history` 30-day rows into Stage 1B
  `:tables` usage and lineage entries."
  [target-catalog multi-level? lineage-rows history-rows]
  (let [global-users (some-> (first history-rows) :distinct_users)
        state        (reduce
                      (fn [acc {:keys [source_table_full_name target_table_full_name created_by event_time]}]
                        (let [src (parse-databricks-full-table-name target-catalog multi-level? source_table_full_name)
                              tgt (parse-databricks-full-table-name target-catalog multi-level? target_table_full_name)
                              ts  (driver.s/->offset-datetime event_time)
                              m1  (if src
                                    (-> acc
                                        (update-in [src :reads] (fnil inc 0))
                                        (cond-> (not (str/blank? created_by))
                                          (update-in [src :users] (fnil conj #{}) created_by))
                                        (cond-> ts
                                          (update-in [src :last_ts]
                                                     (fn [^OffsetDateTime prev]
                                                       (if (or (nil? prev) (.isAfter ts prev)) ts prev))))
                                        (cond-> (and (not (str/blank? target_table_full_name)) (not= src tgt))
                                          (update-in [src :downstream] (fnil conj #{}) target_table_full_name)))
                                    acc)]
                          (if (and tgt (not (str/blank? source_table_full_name)) (not= src tgt))
                            (update-in m1 [tgt :upstream] (fnil conj #{}) source_table_full_name)
                            m1)))
                      {}
                      lineage-rows)]
    (->> (sort-by first state)
         (mapv (fn [[[schema table-name] {:keys [reads users last_ts upstream downstream]}]]
                 (let [user-cnt (cond
                                  (seq users)          (count users)
                                  (some? global-users) (long global-users)
                                  :else                nil)]
                   (cond-> {:table-schema schema
                            :table-name   table-name}
                     (or reads user-cnt last_ts)
                     (assoc :usage (cond-> {:external_read_count_30d (long (or reads 0))}
                                     (some? user-cnt) (assoc :distinct_query_users_30d (long user-cnt))
                                     last_ts          (assoc :last_queried_at last_ts)))

                     (or (seq upstream) (seq downstream))
                     (assoc :lineage {:upstream_tables   (vec (sort upstream))
                                      :downstream_tables (vec (sort downstream))}))))))))

(defmethod driver/describe-usage-and-lineage :databricks
  [driver database & {:keys [schema-names table-names]}]
  (let [{:keys [catalog multi-level-schema]} (driver.conn/effective-details database)
        multi-level? (boolean multi-level-schema)
        schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [lin-res  (driver.s/collect-capability
                       "system.access.table_lineage"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT source_table_full_name, target_table_full_name, created_by, event_time"
                               " FROM `system`.`access`.`table_lineage`"
                               " WHERE event_date >= date_sub(current_date(), 30)"
                               " ORDER BY event_time DESC"
                               " LIMIT 5000")]))
             hist-res (driver.s/collect-capability
                       "system.query.history"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT COUNT(DISTINCT executed_by) AS distinct_users"
                               " FROM `system`.`query`.`history`"
                               " WHERE start_time >= current_timestamp() - INTERVAL 30 DAYS"
                               "   AND execution_status = 'FINISHED'")]))
             entries  (->> (databricks-lineage-and-history-rows->entries
                            catalog multi-level? (:rows lin-res) (:rows hist-res))
                           (filter (fn [{:keys [table-schema table-name]}]
                                     (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                                          (or (nil? table-allow) (contains? table-allow table-name)))))
                           vec)]
         {:capabilities {"table_lineage" (:capability lin-res)
                         "query_history" (:capability hist-res)}
          :tables       entries})))))

(defn databricks-governance-rows->entries
  "Pure helper converting Databricks Unity Catalog `table_tags`, `column_tags`, `column_masks`, and `row_filters` rows
  into Stage 1B governance `:tables` and `:columns` entries."
  [multi-level? table-tag-rows column-tag-rows mask-rows row-filter-rows]
  (let [tbl-acc (as-> {} acc
                  (reduce (fn [m {:keys [catalog_name schema_name table_name tag_name tag_value]}]
                            (if (or (str/blank? table_name) (str/blank? tag_name))
                              m
                              (let [sch (format-databricks-schema multi-level? catalog_name schema_name)]
                                (update-in m [[sch table_name] :tags] (fnil conj [])
                                           {:key tag_name, :value tag_value}))))
                          acc
                          table-tag-rows)
                  (reduce (fn [m {:keys [table_catalog table_schema table_name filter_name]}]
                            (if (or (str/blank? table_name) (str/blank? filter_name))
                              m
                              (let [sch (format-databricks-schema multi-level? table_catalog table_schema)]
                                (-> m
                                    (assoc-in [[sch table_name] :has_row_access_policy] true)
                                    (update-in [[sch table_name] :policy_names] (fnil conj []) filter_name)))))
                          acc
                          row-filter-rows))
        col-acc (as-> {} acc
                  (reduce (fn [m {:keys [catalog_name schema_name table_name column_name tag_name tag_value]}]
                            (if (or (str/blank? table_name) (str/blank? column_name) (str/blank? tag_name))
                              m
                              (let [sch (format-databricks-schema multi-level? catalog_name schema_name)]
                                (update-in m [[sch table_name column_name] :tags] (fnil conj [])
                                           {:key tag_name, :value tag_value}))))
                          acc
                          column-tag-rows)
                  (reduce (fn [m {:keys [table_catalog table_schema table_name column_name mask_name]}]
                            (if (or (str/blank? table_name) (str/blank? column_name) (str/blank? mask_name))
                              m
                              (let [sch (format-databricks-schema multi-level? table_catalog table_schema)]
                                (-> m
                                    (assoc-in [[sch table_name column_name] :is_masked] true)
                                    (assoc-in [[sch table_name column_name] :policy_name] mask_name)))))
                          acc
                          mask-rows))]
    {:tables  (->> (sort-by first tbl-acc)
                   (mapv (fn [[[schema table-name] gov]]
                           {:table-schema schema
                            :table-name   table-name
                            :governance   (cond-> gov
                                            (:policy_names gov)
                                            (update :policy_names #(vec (sort (distinct %)))))})))
     :columns (->> (sort-by first col-acc)
                   (mapv (fn [[[schema table-name col-name] gov]]
                           {:table-schema schema
                            :table-name   table-name
                            :column-name  col-name
                            :governance   gov})))}))

(defmethod driver/describe-governance :databricks
  [driver database & {:keys [schema-names table-names]}]
  (let [{:keys [catalog multi-level-schema]} (driver.conn/effective-details database)
        multi-level? (boolean multi-level-schema)
        schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))
        allow?       (fn [{:keys [table-schema table-name]}]
                       (and (or (nil? schema-allow) (contains? schema-allow table-schema))
                            (or (nil? table-allow) (contains? table-allow table-name))))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [tag-cat-filter (if multi-level?
                              " WHERE NOT STARTSWITH(catalog_name, '__databricks')"
                              " WHERE catalog_name = ?")
             pol-cat-filter (if multi-level?
                              " WHERE NOT STARTSWITH(table_catalog, '__databricks')"
                              " WHERE table_catalog = ?")
             params         (if multi-level? [] [catalog])
             ttags-res      (driver.s/collect-capability
                             "system.information_schema.table_tags"
                             #(jdbc/query {:connection conn}
                                          (into [(str "SELECT catalog_name, schema_name, table_name, tag_name, tag_value"
                                                      " FROM `system`.`information_schema`.`table_tags`"
                                                      tag-cat-filter)]
                                                params)))
             ctags-res      (driver.s/collect-capability
                             "system.information_schema.column_tags"
                             #(jdbc/query {:connection conn}
                                          (into [(str "SELECT catalog_name, schema_name, table_name, column_name, tag_name, tag_value"
                                                      " FROM `system`.`information_schema`.`column_tags`"
                                                      tag-cat-filter)]
                                                params)))
             masks-res      (driver.s/collect-capability
                             "system.information_schema.column_masks"
                             #(jdbc/query {:connection conn}
                                          (into [(str "SELECT table_catalog, table_schema, table_name, column_name, mask_name"
                                                      " FROM `system`.`information_schema`.`column_masks`"
                                                      pol-cat-filter)]
                                                params)))
             rfilt-res      (driver.s/collect-capability
                             "system.information_schema.row_filters"
                             #(jdbc/query {:connection conn}
                                          (into [(str "SELECT table_catalog, table_schema, table_name, filter_name"
                                                      " FROM `system`.`information_schema`.`row_filters`"
                                                      pol-cat-filter)]
                                                params)))
             {:keys [tables columns]} (databricks-governance-rows->entries
                                       multi-level?
                                       (:rows ttags-res)
                                       (:rows ctags-res)
                                       (:rows masks-res)
                                       (:rows rfilt-res))]
         {:capabilities {"table_tags"   (:capability ttags-res)
                         "column_tags"  (:capability ctags-res)
                         "column_masks" (:capability masks-res)
                         "row_filters"  (:capability rfilt-res)}
          :tables       (filterv allow? tables)
          :columns      (filterv allow? columns)})))))
