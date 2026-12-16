(ns metabase.driver.sqlserver
  "Driver for SQLServer databases. Uses the official Microsoft JDBC driver under the hood (pre-0.25.0, used jTDS)."
  (:refer-clojure :exclude [empty? mapv get-in not-empty])
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [clojure.xml :as xml]
   [honey.sql :as sql]
   [honey.sql.helpers :as sql.helpers]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.common :as sql-jdbc.common]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.parameters.substitution :as sql.params.substitution]
   [metabase.driver.sql.pivot :as sql.pivot]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.boolean-to-comparison :as sql.qp.boolean-to-comparison]
   [metabase.driver.sql.query-processor.like-escape-char-built-in :as like-escape-char-built-in]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.options :as lib.options]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util :as u]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.memoize :as memoize]
   [metabase.util.performance :refer [empty? mapv get-in not-empty]]
   [next.jdbc :as next.jdbc])
  (:import
   (com.microsoft.sqlserver.jdbc ISQLServerConnection)
   (java.sql Connection DatabaseMetaData PreparedStatement ResultSet Statement Time Types)
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime)
   (java.time.format DateTimeFormatter)
   (java.util UUID)))

(set! *warn-on-reflection* true)

(driver/register! :sqlserver, :parent #{:sql-jdbc ::like-escape-char-built-in/like-escape-char-built-in})

(defmethod driver/host-carrying-parameters :sqlserver
  [_driver]
  ["serverName" "failoverPartner" "enclaveAttestationUrl"])

(defmethod driver/non-host-parameters :sqlserver
  [_driver]
  ["hostNameInCertificate" "iPAddressPreference" "instanceName" "integratedSecurity" "serverCertificate"
   "serverNameAsACE" "serverPreparedStatementDiscardThreshold" "serverSpn" "trustServerCertificate"])

(doseq [[feature supported?] {:case-sensitivity-string-filter-options false
                              :connection-impersonation               true
                              :connection-impersonation-requires-role true
                              :uuid-type                              true
                              :convert-timezone                       true
                              :rename                                 true
                              :datetime-diff                          true
                              :expression-literals                    true
                              ;; Index sync is turned off across the application as it is not used ATM.
                              :index-info                             false
                              :index/fetch                            true
                              :index/standalone-create                true
                              :now                                    true
                              :regex                                  false
                              :test/jvm-timezone-setting              false
                              :metadata/table-existence-check         true
                              :native-pivot-tables                    true
                              :transforms/python                      true
                              :transforms/table                       true
                              :transforms/index-ddl                   true
                              :transforms/testing                     true
                              :jdbc/statements                        false
                              :describe-default-expr                  true
                              :describe-is-nullable                   true
                              :describe-is-generated                  true
                              :workspace                              true
                              :table-privileges                       true
                              :stage-ctes                             true}]
  (defmethod driver/database-supports? [:sqlserver feature] [_driver _feature _db] supported?))

(defmethod driver/qualified-name-components :sqlserver
  [_driver]
  ;; SQL Server emits `db.schema.table` (3-part) when crossing databases. Single-DB
  ;; queries are typically `schema.table`, but workspace remap rows must be keyed
  ;; on the more general 3-part shape.
  [:db :schema])

(defmethod driver.sql/table-qualification-style :sqlserver
  [_driver]
  :table-qualification-style/db-schema-table)

(defmethod driver.sql/db-slot-value :sqlserver
  [_driver database]
  (:db (:details database)))

(mu/defn- approx-percentiles-supported? :- :boolean
  "Whether `db` has `APPROX_PERCENTILE_CONT` and `APPROX_PERCENTILE_DISC`, which both arrived in SQL Server 2022 (major
  version 16)."
  [db :- ::lib.schema.metadata/database]
  (let [major-version (get-in db [:dbms-version :semantic-version 0] 0)]
    (when (zero? major-version)
      (log/warn "Unable to determine sqlserver's dbms major version. Fallback to 0."))
    (>= major-version 16)))

(mu/defmethod driver/database-supports? [:sqlserver :percentile-aggregations]
  [_ _ db :- ::lib.schema.metadata/database]
  (approx-percentiles-supported? db))

(mu/defmethod driver/database-supports? [:sqlserver :percentile-aggregations/discrete]
  [_ _ db :- ::lib.schema.metadata/database]
  (approx-percentiles-supported? db))

(defmethod driver/db-start-of-week :sqlserver
  [_]
  :sunday)

(defn- quote-schema [s] (sql.u/quote-name :sqlserver :schema s))
(defn- quote-field  [s] (sql.u/quote-name :sqlserver :field s))

(defmethod driver/prettify-native-form :sqlserver
  [_ native-form]
  (sql.u/format-sql-and-fix-params :tsql native-form))

;; See the list here: https://docs.microsoft.com/en-us/sql/connect/jdbc/using-basic-data-types
(defmethod sql-jdbc.sync/database-type->base-type :sqlserver
  [_ column-type]
  ({:bigint           :type/BigInteger
    :binary           :type/*
    :bit              :type/Boolean ; actually this is 1 / 0 instead of true / false ...
    :char             :type/Text
    :cursor           :type/*
    :date             :type/Date
    :datetime         :type/DateTime
    :datetime2        :type/DateTime
    :datetimeoffset   :type/DateTimeWithZoneOffset
    :decimal          :type/Decimal
    :float            :type/Float
    :geography        :type/*
    :geometry         :type/*
    :hierarchyid      :type/*
    :image            :type/*
    :int              :type/Integer
    :money            :type/Decimal
    :nchar            :type/Text
    :ntext            :type/Text
    :numeric          :type/Decimal
    :nvarchar         :type/Text
    :real             :type/Float
    :smalldatetime    :type/DateTime
    :smallint         :type/Integer
    :smallmoney       :type/Decimal
    :sql_variant      :type/*
    :table            :type/*
    :text             :type/Text
    :time             :type/Time
    :timestamp        :type/* ; not a standard SQL timestamp, see https://msdn.microsoft.com/en-us/library/ms182776.aspx
    :tinyint          :type/Integer
    :uniqueidentifier :type/UUID
    :varbinary        :type/*
    :varchar          :type/Text
    :xml              :type/*
    ;; auto-incrementing integer (ie pk) field
    (keyword "tinyint identity")  :type/Integer
    (keyword "smallint identity") :type/Integer
    (keyword "int identity")      :type/Integer
    (keyword "bigint identity")   :type/BigInteger
    (keyword "decimal identity")  :type/Decimal
    (keyword "numeric identity")  :type/Decimal} column-type))

(def ^:private jdbc-type->base-type
  {Types/BIGINT                  :type/BigInteger
   Types/BIT                     :type/Boolean
   Types/BOOLEAN                 :type/Boolean
   Types/CHAR                    :type/Text
   Types/DATE                    :type/Date
   Types/DECIMAL                 :type/Decimal
   Types/DOUBLE                  :type/Float
   Types/FLOAT                   :type/Float
   Types/INTEGER                 :type/Integer
   Types/LONGNVARCHAR            :type/Text
   Types/LONGVARCHAR             :type/Text
   Types/NCHAR                   :type/Text
   Types/NUMERIC                 :type/Decimal
   Types/NVARCHAR                :type/Text
   Types/REAL                    :type/Float
   Types/SMALLINT                :type/Integer
   Types/TIME                    :type/Time
   Types/TIME_WITH_TIMEZONE      :type/TimeWithTZ
   Types/TIMESTAMP               :type/DateTime
   Types/TIMESTAMP_WITH_TIMEZONE :type/DateTimeWithZoneOffset
   Types/TINYINT                 :type/Integer
   Types/VARCHAR                 :type/Text})

(defmethod sql-jdbc.sync/describe-table-fields :sqlserver
  [driver conn table db-name-or-nil]
  ;; When TYPE_NAME is a user-defined type alias (`CREATE TYPE Key10 FROM varchar(10)`),
  ;; `database-type->base-type` can't resolve it. The MSSQL JDBC driver already exposes the underlying
  ;; base type as `DATA_TYPE` (a `java.sql.Types` code), so use it as a fallback. `:database-type` stays
  ;; the alias name, so the original type is still visible in field metadata.
  (into #{}
        (map (fn [{:keys [base-type jdbc-type] :as col}]
               (cond-> col
                 (= base-type :type/*) (assoc :base-type (get jdbc-type->base-type jdbc-type base-type)))))
        ((get-method sql-jdbc.sync/describe-table-fields :sql-jdbc) driver conn table db-name-or-nil)))

(defmulti ^:private type->database-type
  "Internal type->database-type multimethod for SQL Server that dispatches on type."
  {:arglists '([type])}
  identity)

(defmethod type->database-type :type/Boolean [_] [:bit])
(defmethod type->database-type :type/Date [_] [:date])
(defmethod type->database-type :type/DateTime [_] [:datetime2])
(defmethod type->database-type :type/DateTimeWithTZ [_] [:datetimeoffset])
(defmethod type->database-type :type/Decimal [_] [:decimal])
(defmethod type->database-type :type/Float [_] [:float])
(defmethod type->database-type :type/Integer [_] [:int])
(defmethod type->database-type :type/Number [_] [:bigint])
(defmethod type->database-type :type/BigInteger [_] [:bigint])
;; not `text` -- SQL Server forbids comparing, sorting, or grouping text/ntext columns
;; (IS NULL and LIKE only); nvarchar(max) is equally unbounded without the restriction.
(defmethod type->database-type :type/Text [_] [[:raw "nvarchar(max)"]])
(defmethod type->database-type :type/Time [_] [:time])
(defmethod type->database-type :type/UUID [_] [:uniqueidentifier])

(defmethod driver/type->database-type :sqlserver
  [_driver base-type]
  (type->database-type base-type))

(defmethod sql-jdbc.conn/connection-details->spec :sqlserver
  [_ {:keys [user password db host port instance domain ssl auth-mode
             ad-client-id ad-client-secret ad-managed-identity-client-id]
      :or   {user "dbuser", password "dbpassword", db "", host "localhost"
             auth-mode "sql"}
      :as   details}]
  (let [base       {:applicationName    driver-api/mb-version-and-process-identifier
                    :subprotocol        "sqlserver"
                    ;; it looks like the only thing that actually needs to be passed as the `subname` is the host;
                    ;; everything else can be passed as part of the Properties. Passing them as Properties (instead of
                    ;; part of the `:subname`) is preferable because they support things like passwords with special
                    ;; characters.
                    :subname            (str "//" host)
                    :database           db
                    ;; Wait up to 10 seconds for connection success. If we get no response by then, consider the
                    ;; connection failed.
                    :loginTimeout       10
                    :encrypt            (boolean ssl)
                    ;; only crazy people would want this. See
                    ;; https://docs.microsoft.com/en-us/sql/connect/jdbc/configuring-how-java-sql-time-values-are-sent-to-the-server?view=sql-server-ver15
                    :sendTimeAsDatetime false}
        auth-props (case auth-mode
                     ;; https://learn.microsoft.com/en-us/sql/connect/jdbc/connecting-using-azure-active-directory-authentication?view=sql-server-ver17#connect-using-activedirectoryserviceprincipal-authentication-mode
                     "ad-service-principal"
                     {:authentication "ActiveDirectoryServicePrincipal"
                      :user           ad-client-id
                      :password       ad-client-secret}

                     ;; https://learn.microsoft.com/en-us/sql/connect/jdbc/connecting-using-azure-active-directory-authentication?view=sql-server-ver17#connect-using-activedirectoryserviceprincipalcertificate-authentication-mode
                     "ad-service-principal-certificate"
                     (let [cert-file     (driver-api/secret-value-as-file!  :sqlserver details "ad-client-certificate")
                           cert-password (driver-api/secret-value-as-string :sqlserver details "ad-client-certificate-password")
                           key-file      (driver-api/secret-value-as-file!  :sqlserver details "ad-client-key")
                           key-password  (driver-api/secret-value-as-string :sqlserver details "ad-client-key-password")]
                       (cond-> {:authentication    "ActiveDirectoryServicePrincipalCertificate"
                                :user              ad-client-id
                                :clientCertificate cert-file}
                         (not (str/blank? cert-password)) (assoc :password cert-password)
                         key-file                         (assoc :clientKey key-file)
                         (not (str/blank? key-password))  (assoc :clientKeyPassword key-password)))

                     ;; https://learn.microsoft.com/en-us/sql/connect/jdbc/connecting-using-azure-active-directory-authentication?view=sql-server-ver17#connect-using-activedirectorymanagedidentity-authentication-mode
                     ;; Managed identity pulls a token from the Azure Instance Metadata Service of the Metabase
                     ;; host, i.e. it authenticates as the host's cloud identity rather than something the admin
                     ;; chose. Metabase Cloud runs on AWS, where the endpoint does not exist at all; even on an
                     ;; Azure host it would be ambient-authority auth.
                     ;; Missing :user = default identity; set :user for user-assigned managed identity.
                     "ad-managed-identity"
                     (do
                       (when (driver-api/is-hosted?)
                         (throw (ex-info (tru (str "Azure AD managed identity is not available on Metabase Cloud. "
                                                   "Use an Azure AD service principal or SQL Server authentication."))
                                         {:auth-mode auth-mode})))
                       (cond-> {:authentication "ActiveDirectoryManagedIdentity"}
                         (not (str/blank? ad-managed-identity-client-id))
                         (assoc :user ad-managed-identity-client-id)))

                     ;; "sql" (default), nil (legacy connections without auth-mode), or any unknown value.
                     ;; apparently specifying `domain` with the official SQLServer driver is done like
                     ;; `user:domain\user` as opposed to specifying them separately as with jTDS. See also:
                     ;; https://social.technet.microsoft.com/Forums/sqlserver/en-US/bc1373f5-cb40-479d-9770-da1221a0bc95/connecting-to-sql-server-in-a-different-domain-using-jdbc-driver?forum=sqldataaccess
                     {:user     (str (when domain (str domain "\\")) user)
                      :password password})]
    (-> (merge base auth-props)
        ;; only include `port` if it is specified; leave out for dynamic port: see
        ;; https://github.com/metabase/metabase/issues/7597
        ;; only include `instanceName` if supplied — mssql-jdbc treats an empty string as a named instance and
        ;; initiates SQL Server Browser lookup, which breaks Microsoft Fabric / Synapse serverless endpoints
        ;; that drop the connection whenever the property is present (#81270)
        (merge (when port {:port port})
               (when-not (str/blank? instance) {:instanceName instance}))
        (sql-jdbc.common/handle-additional-options details, :seperator-style :semicolon))))

(def ^:private sqlserver-disallowed-parameters
  [;; Instantiates an arbitrary class
   "socketFactoryClass"
   ;; The constructor argument for `socketFactoryClass`
   "socketFactoryConstructorArg"
   ;; Instantiates an arbitrary class
   "trustManagerClass"
   ;; The constructor argument for `trustManagerClass`
   "trustManagerConstructorArg"
   ;; Instantiates an arbitrary class
   "accessTokenCallbackClass"])

(defmethod driver/disallowed-connection-parameters :sqlserver
  [driver]
  (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver) sqlserver-disallowed-parameters))

(defmethod driver/validate-db-details! :sqlserver
  [driver {:keys [host] :as details}]
  ;; `host` is written into the connection string too, so a property can be smuggled in through it after a `;`
  (when-let [match (driver.u/disallowed-connection-parameter driver host)]
    (throw (ex-info "Potentially dangerous keys in connection details" {:status-code 400, :disallowed-key match})))
  (driver.u/validate-connection-parameters! driver details))

(defmethod driver/can-connect? :sqlserver
  [driver details]
  (driver/validate-db-details! driver details)
  ((get-method driver/can-connect? :sql-jdbc) driver details))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *field-options*
  "The options part of the `:field` clause we're currently compiling."
  nil)

(defmethod sql.qp/->honeysql [:sqlserver :field]
  [driver [_ options _ :as field-clause]]
  (let [parent-method (get-method sql.qp/->honeysql [:sql :field])]
    (binding [*field-options* options]
      (parent-method driver field-clause))))

;; SQL Server's `GROUPING()` is single-arg only. `GROUPING_ID(a, b, ...)` is its multi-arg counterpart.
(defmethod sql.pivot/pivot-grouping-hsql :sqlserver
  [_driver exprs]
  (into [::sql.pivot/grouping-id-fn] exprs))

(defn- maybe-inline-number [x]
  (if (number? x)
    [:inline x]
    x))

(def ^:private allowed-dateparts
  #{:year :quarter :month :dayofyear :day :week :iso_week :weekday
    :hour :minute :second :millisecond :microsecond :nanosecond})

(defn- datepart-token [unit]
  (when-not (contains? allowed-dateparts unit)
    (throw (ex-info (str "Invalid temporal unit: " (pr-str unit)) {:unit unit})))
  (name unit))

;; See https://docs.microsoft.com/en-us/sql/t-sql/functions/datepart-transact-sql?view=sql-server-ver15
(defn- date-part [unit expr]
  (-> [:datepart [:raw (datepart-token unit)] expr]
      (h2x/with-database-type-info "integer")))

(defn- date-add [unit & exprs]
  (into [:dateadd [:raw (datepart-token unit)]]
        (map maybe-inline-number)
        exprs))

(defn- date-diff [unit x y]
  [:datediff_big [:raw (datepart-token unit)] x y])

;; See https://docs.microsoft.com/en-us/sql/t-sql/functions/date-and-time-data-types-and-functions-transact-sql for
;; details on the functions we're using.

(defmethod sql.qp/date [:sqlserver :default]
  [_driver _unit expr]
  expr)

(defmethod sql.qp/date [:sqlserver :second-of-minute]
  [_driver _unit expr]
  (date-part :second expr))

(defn- time-from-parts [hour minute second fraction precision]
  (-> (into [:TimeFromParts]
            (map maybe-inline-number)
            [hour minute second fraction precision])
      (h2x/with-database-type-info "time")))

(defmethod sql.qp/date [:sqlserver :minute]
  [_driver _unit expr]
  (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (time-from-parts (date-part :hour expr) (date-part :minute expr) 0 0 0)
    (h2x/maybe-cast :smalldatetime expr)))

(defmethod sql.qp/date [:sqlserver :minute-of-hour]
  [_ _ expr]
  (date-part :minute expr))

(defn- date-time-2-from-parts [year month day hour minute second fraction precision]
  (-> (into [:datetime2fromparts]
            (map maybe-inline-number)
            [year month day hour minute second fraction precision])
      (h2x/with-database-type-info "datetime2")))

(defn- from-date-expression
  "When truncating to date-sized chunks (year, quarter, month, week, day) we use the `:DateFromParts` function, which
  returns a `:date` (Metabase `:type/Date`). But truncation is not supposed to change the type of the column!

  This returns the `:DateFromParts` expression if the original field is `:type/Date`; otherwise (eg. `:type/DateTime`)
  it casts to `:datetime2`."
  [base-expr day-expr]
  (if (or (= (:base-type *field-options*) :type/Date)
          (match/match-one base-expr [::h2x/typed _ {:database-type #{:date "date"}}] true))
    day-expr
    (h2x/cast :datetime2 day-expr)))

(defmethod sql.qp/date [:sqlserver :hour]
  [_driver _unit expr]
  (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (time-from-parts (date-part :hour expr) 0 0 0 0)
    (date-time-2-from-parts (h2x/year expr) (h2x/month expr) (h2x/day expr) (date-part :hour expr) 0 0 0 0)))

(defmethod sql.qp/date [:sqlserver :hour-of-day]
  [_driver _unit expr]
  (date-part :hour expr))

;; TODO -- if we ever allow db-start-of-week to vary based on db localization settings, this should be replaced
;; with something using the new system
;; Issue: https://github.com/metabase/metabase/issues/39386
(defn- weekday
  "Wrapper around (date-part :weekday ...) to account for potentially varying @@DATEFIRST.
  `((dow + @@DATEFIRST - 1) % 7) + 1` shifts the day-of-week into the range [1, 7] and propagates NULL."
  [expr]
  (h2x/+ (h2x/mod (h2x/- (h2x/+ (date-part :weekday expr) [:raw "@@DATEFIRST"]) [:inline 1])
                  [:inline 7])
         [:inline 1]))

(defmethod sql.qp/date [:sqlserver :day]
  [_driver _unit expr]
  ;; `::optimized-bucketing?` is added by `optimized-temporal-buckets`; this signifies that we can use more efficient
  ;; SQL functions like `day()` that don't return a full DATE. See `optimized-temporal-buckets` below for more info.
  (if (::optimized-bucketing? *field-options*)
    (h2x/day expr)
    (from-date-expression expr [:DateFromParts (h2x/year expr) (h2x/month expr) (h2x/day expr)])))

(defmethod sql.qp/date [:sqlserver :day-of-week]
  [_driver _unit expr]
  (sql.qp/adjust-day-of-week :sqlserver (weekday expr)))

(defmethod sql.qp/date [:sqlserver :day-of-month]
  [_driver _unit expr]
  (date-part :day expr))

(defmethod sql.qp/date [:sqlserver :day-of-year]
  [_driver _unit expr]
  (date-part :dayofyear expr))

;; Subtract the number of days needed to bring us to the first day of the week, then convert to back to original type
(defn- trunc-week
  [expr]
  (let [original-type (if (= "datetimeoffset" (h2x/type-info->db-type (h2x/type-info expr)))
                        "datetimeoffset"
                        "datetime")]
    (h2x/cast original-type
              (date-add :day
                        (h2x/- 1 (weekday expr))
                        (h2x/->date expr)))))

(defmethod sql.qp/date [:sqlserver :week]
  [driver _ expr]
  (sql.qp/adjust-start-of-week driver trunc-week expr))

(defmethod sql.qp/date [:sqlserver :week-of-year-iso]
  [_ _ expr]
  (date-part :iso_week expr))

(defmethod sql.qp/date [:sqlserver :month]
  [_ _ expr]
  (if (::optimized-bucketing? *field-options*)
    (h2x/month expr)
    (from-date-expression expr [:DateFromParts (h2x/year expr) (h2x/month expr) [:inline 1]])))

(defmethod sql.qp/date [:sqlserver :month-of-year]
  [_driver _unit expr]
  (date-part :month expr))

;; Format date as yyyy-01-01 then add the appropriate number of quarter
;; Equivalent SQL:
;;     DATEADD(quarter, DATEPART(quarter, %s) - 1, FORMAT(%s, 'yyyy-01-01'))
(defmethod sql.qp/date [:sqlserver :quarter]
  [_driver _unit expr]
  (->> [:DateFromParts (h2x/year expr) [:inline 1] [:inline 1]]
       (date-add :quarter (h2x/dec (date-part :quarter expr)))
       (from-date-expression expr)))

(defmethod sql.qp/date [:sqlserver :quarter-of-year]
  [_driver _unit expr]
  (date-part :quarter expr))

(defmethod sql.qp/date [:sqlserver :year]
  [_driver _unit expr]
  (if (::optimized-bucketing? *field-options*)
    (h2x/year expr)
    (from-date-expression expr [:DateFromParts (h2x/year expr) [:inline 1] [:inline 1]])))

(defmethod sql.qp/date [:sqlserver :year-of-era]
  [_driver _unit expr]
  (date-part :year expr))

(defmethod sql.qp/add-interval-honeysql-form :sqlserver
  [_ hsql-form amount unit]
  (date-add unit amount hsql-form))

;; The second argument to DATEADD() gets casted to a 32-bit integer. BIGINT is 64 bites, so we tend to run into
;; integer overflow errors (especially for millisecond timestamps).
;; Work around this by converting the timestamps to minutes instead before calling DATEADD().
;;
;; NOTE: In SQL Server 2025 (17.x) + this is no longer
;; true (https://learn.microsoft.com/en-us/sql/t-sql/functions/dateadd-transact-sql?view=sql-server-ver17):
;;
;; > In SQL Server 2025 (17.x) Preview, Azure SQL Database, Azure SQL Managed Instance and SQL database in Microsoft
;; > Fabric Preview, number can be expressed as a bigint. This feature is in preview.

(defn- supports-bigint-date-add? []
  (some-> (driver-api/metadata-provider)
          driver-api/database
          :dbms-version
          :semantic-version
          first
          (>= 17)))

(def ^:private nineteen-seventy (h2x/cast :datetime2 (h2x/literal "1970-01-01 00:00:00.000")))

(defn- unix-timestamp->honeysql [expr unit num-per-minute]
  (if (supports-bigint-date-add?)
    (date-add unit expr nineteen-seventy)
    (->> nineteen-seventy
         (date-add :minute (h2x// expr num-per-minute))
         (date-add unit (h2x/mod expr num-per-minute)))))

(defmethod sql.qp/unix-timestamp->honeysql [:sqlserver :seconds]
  [_driver _precision expr]
  (unix-timestamp->honeysql expr :second 60))

(defmethod sql.qp/unix-timestamp->honeysql [:sqlserver :milliseconds]
  [_driver _precision expr]
  (unix-timestamp->honeysql expr :millisecond (* 60 1000)))

(defmethod sql.qp/unix-timestamp->honeysql [:sqlserver :microseconds]
  [_driver _precision expr]
  (unix-timestamp->honeysql expr :microsecond (* 60 1000 1000)))

;;; 60 ✕ 10^9 is still larger than `Integer/MAX_VALUE` (i.e., the max value for a 32-bit integer) so it STILL results
;;; in integer overflows even if we modulo by the number per minute... we actually have to split this up into three
;;; parts to avoid the overflow.
(defmethod sql.qp/unix-timestamp->honeysql [:sqlserver :nanoseconds]
  [_driver _precision expr]
  (if (supports-bigint-date-add?)
    (date-add :nanosecond expr nineteen-seventy)
    (let [num-per-minute (* 60 1000 1000 1000)
          num-per-second (* 1000 1000 1000)]
      (->> nineteen-seventy
           (date-add :minute (h2x// expr num-per-minute))
           (date-add :second (-> expr
                                 (h2x/mod num-per-minute)
                                 (h2x// num-per-second)))
           (date-add :nanosecond (h2x/mod expr num-per-second))))))

(defmethod sql.qp/float-dbtype :sqlserver
  [_]
  :float)

(defn- sanitize-contents
  "Parsed xml may contain whitespace elements as `\"\n\n\t\t\"` in its contents. Leave only maps in content for
  purposes of [[zone-id->windows-zone]]."
  [parsed]
  (match/replace-all parsed
    {:content #'seq} (update &match :content (partial filter map?))))

(defonce
  ^{:private true
    :doc     "A map of all zone-id to the corresponding windows-zone.
             I.e {\"Asia/Tokyo\" \"Tokyo Standard Time\"}"}
  zone-id->windows-zone
  (let [parsed (-> (io/resource "timezones/windowsZones.xml")
                   io/input-stream
                   xml/parse)
        sanitized (sanitize-contents parsed)
        data (-> sanitized :content second :content first :content)]
    (->> (for [mapZone data
               :let [attrs       (:attrs mapZone)
                     window-zone (:other attrs)
                     zone-ids    (str/split (:type attrs) #" ")]]
           (zipmap zone-ids (repeat window-zone)))
         (apply merge {"UTC" "UTC"}))))

(defmethod sql.qp/->honeysql [:sqlserver :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [expr            (sql.qp/->honeysql driver arg)
        datetimeoffset? (or (sql.qp.u/field-with-tz? arg)
                            (h2x/is-of-type? expr "datetimeoffset"))
        _               (sql.u/validate-convert-timezone-args datetimeoffset? target-timezone source-timezone)
        ;; `AT TIME ZONE` rejects a `date` argument (error 8116), so cast dates to `datetime2` first (#27186).
        expr            (if (or (instance? LocalDate expr)
                                (h2x/is-of-type? expr "date"))
                          (h2x/cast "datetime2" expr)
                          expr)]
    (-> (if datetimeoffset?
          expr
          (h2x/at-time-zone expr (zone-id->windows-zone source-timezone)))
        (h2x/at-time-zone (zone-id->windows-zone target-timezone))
        h2x/->datetime)))

(defmethod sql.qp/->honeysql [:sqlserver :datetime-diff]
  [driver [_ _opts x y unit]]
  (let [x (sql.qp/->honeysql driver x)
        y (sql.qp/->honeysql driver y)
        _ (sql.qp/datetime-diff-check-args x y (partial re-find #"(?i)^(timestamp|date)"))
        x (if (h2x/is-of-type? x "datetimeoffset")
            (h2x/at-time-zone x (zone-id->windows-zone (driver-api/results-timezone-id)))
            x)
        x (h2x/cast "datetime2" x)
        y (if (h2x/is-of-type? y "datetimeoffset")
            (h2x/at-time-zone y (zone-id->windows-zone (driver-api/results-timezone-id)))
            y)
        y (h2x/cast "datetime2" y)]
    (sql.qp/datetime-diff driver unit x y)))

(defmethod sql.qp/datetime-diff [:sqlserver :year]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 12))

(defmethod sql.qp/datetime-diff [:sqlserver :quarter]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 3))

(defmethod sql.qp/datetime-diff [:sqlserver :month]
  [_driver _unit x y]
  (h2x/+ (date-diff :month x y)
         ;; datediff counts month boundaries not whole months, so we need to adjust
         ;; if x<y but x>y in the month calendar then subtract one month
         ;; if x>y but x<y in the month calendar then add one month
         [:case
          [:and [:< x y] [:> (date-part :day x) (date-part :day y)]] -1
          [:and [:> x y] [:< (date-part :day x) (date-part :day y)]] 1
          :else 0]))

(defmethod sql.qp/datetime-diff [:sqlserver :week] [_driver _unit x y] (h2x// (date-diff :day x y) 7))
(defmethod sql.qp/datetime-diff [:sqlserver :day] [_driver _unit x y] (date-diff :day x y))
(defmethod sql.qp/datetime-diff [:sqlserver :hour] [_driver _unit x y] (h2x// (date-diff :millisecond x y) 3600000))
(defmethod sql.qp/datetime-diff [:sqlserver :minute] [_driver _unit x y] (date-diff :minute x y))
(defmethod sql.qp/datetime-diff [:sqlserver :second] [_driver _unit x y] (date-diff :second x y))

(defn- comparison-lhs-datetimeoffset?
  "True when [[sql.qp/*parent-honeysql-col-type-info*]] indicates the LHS of the enclosing comparison is a
  `datetimeoffset` column."
  [parent-info]
  (or (= "datetimeoffset" (:database-type parent-info))
      (isa? (:effective-type parent-info) :type/DateTimeWithZoneOffset)
      (isa? (:base-type parent-info) :type/DateTimeWithZoneOffset)))

(defn- maybe-attach-report-timezone
  "Wrap `rhs` in `AT TIME ZONE '<report-tz-windows-name>'` when:

    - the LHS of the enclosing comparison is a `datetimeoffset` column,
    - a report timezone is configured, and
    - `rhs` is a naive `datetime`/`datetime2` (nothing to preserve).

  Otherwise return `rhs` unchanged. This restores the report-timezone offset that date bucketing drops.
  Without it, SQL Server implicitly treats a naive `datetime2` as offset +00:00 when comparing against
  `datetimeoffset`, shifting the filter window by the report tz offset (#78612)."
  [rhs]
  (let [report-windows-tz (some-> (driver-api/requested-timezone-id) zone-id->windows-zone)
        rhs-naive?        (contains? #{"datetime" "datetime2"}
                                     (h2x/type-info->db-type (h2x/type-info rhs)))]
    (cond-> rhs
      (and report-windows-tz
           rhs-naive?
           (comparison-lhs-datetimeoffset? sql.qp/*parent-honeysql-col-type-info*))
      (h2x/at-time-zone report-windows-tz))))

(defmethod sql.qp/->honeysql [:sqlserver :relative-datetime]
  [driver clause]
  (maybe-attach-report-timezone
   ((get-method sql.qp/->honeysql [:sql :relative-datetime]) driver clause)))

(defmethod sql.qp/->honeysql [:sqlserver :absolute-datetime]
  [driver clause]
  (maybe-attach-report-timezone
   ((get-method sql.qp/->honeysql [:sql :absolute-datetime]) driver clause)))

(defmethod sql.qp/cast-temporal-string [:sqlserver :Coercion/ISO8601->DateTime]
  [_driver _semantic_type expr]
  (h2x/->datetime expr))

(defmethod sql.qp/cast-temporal-string [:sqlserver :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _semantic_type expr]
  ;; "20190421164300" -> "2019-04-21 16:43:00"
  ;;                          5  8  11 14 17
  (let [formatted (reduce (fn [expr [index c]]
                            [:stuff expr index 0 c])
                          expr
                          [[5 "-"]
                           [8 "-"]
                           [11 " "]
                           [14 ":"]
                           [17 ":"]])]
    ;; 20 is ODBC canonical yyyy-mm-dd hh:mi:ss (24h). I couldn't find a way to use an arbitrary format string when
    ;; parsing and SO seems to push towards manually formatting a string and then parsing with one of the available
    ;; formats. Not great.
    [:convert [:raw "datetime2"] formatted 20]))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :limit]
  [_driver _top-level-clause honeysql-form {value :limit}]
  (-> honeysql-form
      (dissoc :select)
      (assoc :select-top (into [(sql.qp/inline-num value)] (:select honeysql-form)))))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :page]
  [_driver _top-level-clause honeysql-form {{:keys [items page]} :page}]
  (-> honeysql-form
      ;; SQL Server rejects OFFSET/FETCH without an ORDER BY (#81988). Supply a placeholder when the
      ;; caller didn't provide one; the row order is unspecified either way.
      (cond-> (empty? (:order-by honeysql-form))
        (assoc :order-by [[{:select [nil]}]]))
      (assoc :offset (sql.qp/inline-num (* items (dec page)))
             :fetch  (sql.qp/inline-num items))))

(defn- optimized-temporal-buckets
  "If `field-clause` is being truncated temporally to `:year`, `:month`, or `:day`, return a optimized set of
  replacement `:field` clauses that we can use to generate more efficient SQL. Otherwise returns `nil`.

    (optimized-temporal-buckets [:field 1 {:temporal-unit :month])
    ;; ->
    [[:field 1 {:temporal-unit :year, ::optimized-bucketing? true}]
     [:field 1 {:temporal-unit :month, ::optimized-bucketing? true}]]

  How is this used? Without optimization, we used to generate SQL like

    SELECT DateFromParts(year(field), month(field), 1), count(*)
    FROM table
    GROUP BY DateFromParts(year(field), month(field), 1)
    ORDER BY DateFromParts(year(field), month(field), 1) ASC

  The optimized SQL we generate instead looks like

    SELECT DateFromParts(year(field), month(field), 1), count(*)
    FROM table
    GROUP BY year(field), month(field)
    ORDER BY year(field) ASC, month(field) ASC

  The `year`, `month`, and `day` can make use of indexes whereas `DateFromParts` cannot. The optimized version of the
  query is much more efficient. See #9934 for more details."
  [field-clause]
  (when (driver-api/is-clause? :field field-clause)
    (let [[_ {:keys [temporal-unit], :as opts} id-or-name] field-clause]
      (when (#{:year :month :day} temporal-unit)
        (mapv
         (fn [unit]
           [:field (assoc opts :temporal-unit unit, ::optimized-bucketing? true) id-or-name])
         (case temporal-unit
           :year  [:year]
           :month [:year :month]
           :day   [:year :month :day]))))))

(defn- optimize-breakout-clauses
  "Optimize `breakout-clauses` using `optimized-temporal-buckets`, if possible."
  [breakout-clauses]
  (vec
   (mapcat
    (fn [breakout]
      (or (optimized-temporal-buckets breakout)
          [breakout]))
    breakout-clauses)))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :breakout]
  [driver _ honeysql-form {breakout-fields :breakout, fields-fields :fields :as _query}]
  ;; this is basically the same implementation as the default one in the `sql.qp` namespace, the only difference is
  ;; that we optimize the fields in the GROUP BY clause using `optimize-breakout-clauses`.
  (let [optimized      (optimize-breakout-clauses breakout-fields)
        unique-name-fn (driver-api/unique-name-generator)]
    (as-> honeysql-form new-hsql
      ;; we can still use the "unoptimized" version of the breakout for the SELECT... e.g.
      ;;
      ;;    SELECT DateFromParts(year(field), month(field), 1)
      (apply sql.helpers/select new-hsql (->> breakout-fields
                                              (remove (set fields-fields))
                                              (mapv (fn [field-clause]
                                                      (sql.qp/as driver field-clause unique-name-fn)))))
      ;; For the GROUP BY, we replace the unoptimized fields with the optimized ones, e.g.
      ;;
      ;;    GROUP BY year(field), month(field)
      (apply sql.helpers/group-by new-hsql (mapv (partial sql.qp/->honeysql driver) optimized))
      ;; remove duplicate group by clauses (from the optimize breakout clauses stuff)
      (update new-hsql :group-by distinct))))

(defn- maybe-add-cast
  "Tell [[sql.qp/as]] to insert a cast to :bit for boolean expressions. This ensures the :type/Boolean is
  preserved in results metadata, so downstream questions and query stages can use the column in contexts
  where a boolean is required; otherwise, SQL Server returns a value of type int for `SELECT 1 AS MyBool`.
  For comparison expressions (e.g. [:> field1 field2]), tell [[sql.qp/as]] to wrap it in a case statement
  and then cast it to a :bit. See #53805 for more details."
  [clause]
  (cond-> clause
    (sql.qp.boolean-to-comparison/predicate-expression-clause? clause)
    (lib.options/update-options assoc ::sql.qp/add-cast :bit ::sql.qp/wrap-in-case true)

    (sql.qp.boolean-to-comparison/boolean-expression-clause? clause)
    (lib.options/update-options assoc ::sql.qp/add-cast :bit)))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :fields]
  [driver _ honeysql-form query]
  (let [parent-method (get-method sql.qp/apply-top-level-clause [:sql :fields])]
    (->> (update query :fields #(mapv maybe-add-cast %))
         (parent-method driver :fields honeysql-form))))

(defn- optimize-order-by-subclauses
  "Optimize `:order-by` `subclauses` using [[optimized-temporal-buckets]], if possible."
  [subclauses]
  (vec
   (mapcat
    (fn [[direction opts field :as subclause]]
      (if-let [optimized (optimized-temporal-buckets field)]
        (for [optimized-clause optimized]
          [direction opts optimized-clause])
        [subclause]))
    subclauses)))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :order-by]
  [driver _ honeysql-form query]
  ;; similar to the way we optimize GROUP BY above, optimize temporal bucketing in the ORDER BY if possible, because
  ;; year(), month(), and day() can make use of indexes while DateFromParts() cannot.
  (let [query         (update query :order-by optimize-order-by-subclauses)
        parent-method (get-method sql.qp/apply-top-level-clause [:sql :order-by])]
    (-> (parent-method driver :order-by honeysql-form query)
        ;; order bys have to be distinct in SQL Server!!!!!!!1
        (update :order-by distinct))))

(defn- boolean->comparison [clause]
  (sql.qp.boolean-to-comparison/boolean->comparison clause))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :filter]
  [driver _k honeysql-form query]
  (let [parent-method (get-method sql.qp/apply-top-level-clause [:sql :filter])]
    (->> (update query :filter boolean->comparison)
         (parent-method driver :filter honeysql-form))))

(defmethod sql.qp/apply-top-level-clause [:sqlserver :filters]
  [driver _k honeysql-form query]
  (let [parent-method (get-method sql.qp/apply-top-level-clause [:sql :filters])]
    (->> (update query :filters #(mapv boolean->comparison %))
         (parent-method driver :filters honeysql-form))))

;; SQL Server doesn't like backslashes as the escape character for `LIKE` clauses. Use character classes instead to
;; escape the `LIKE` metacharacters `%` and `_`.
(defmethod sql.qp/escape-like-pattern :sqlserver
  [_driver like-pattern]
  (-> like-pattern
      (str/replace "["  "[[]")
      (str/replace "\\" "[\\]")
      (str/replace "%"  "[%]")
      (str/replace "_"  "[_]")))

;; SQLServer doesn't support `TRUE`/`FALSE`; it uses `1`/`0`, respectively; convert these booleans to numbers.
(defmethod sql.qp/->honeysql [:sqlserver Boolean]
  [_ bool]
  [:inline (if bool 1 0)])

(defmethod sql.qp/->honeysql [:sqlserver :and]
  [driver clause]
  (->> (mapv boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :and]) driver)))

(defmethod sql.qp/->honeysql [:sqlserver :or]
  [driver clause]
  (->> (mapv boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :or]) driver)))

(defmethod sql.qp/->honeysql [:sqlserver :not]
  [driver clause]
  (->> (mapv boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :not]) driver)))

(defmethod sql.qp/->honeysql [:sqlserver :case]
  [driver clause]
  (->> (sql.qp.boolean-to-comparison/case-boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :case]) driver)))

(defmethod sql.qp/->honeysql [:sqlserver Time]
  [_ time-value]
  (h2x/->time time-value))

(defmethod sql.qp/->honeysql [:sqlserver :stddev]
  [driver [_ _opts field]]
  [:stdevp (sql.qp/->honeysql driver field)])

(defmethod sql.qp/->honeysql [:sqlserver :var]
  [driver [_ _opts field]]
  [:varp (sql.qp/->honeysql driver field)])

(defmethod sql.qp/->honeysql [:sqlserver :substring]
  [driver [_ _opts arg start length]]
  (if length
    [:substring (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver start) (sql.qp/->honeysql driver length)]
    [:substring (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver start) [:len (sql.qp/->honeysql driver arg)]]))

(defmethod sql.qp/->honeysql [:sqlserver :length]
  [driver [_ _opts arg]]
  [:len (sql.qp/->honeysql driver arg)])

(defmethod sql.qp/->honeysql [:sqlserver :ceil]
  [driver [_ _opts arg]]
  [:ceiling (sql.qp/->honeysql driver arg)])

(defmethod sql.qp/->honeysql [:sqlserver :round]
  [driver [_ _opts arg]]
  [:round (h2x/cast :float (sql.qp/->honeysql driver arg)) 0])

(defmethod sql.qp/->honeysql [:sqlserver :power]
  [driver [_ _opts arg power]]
  [:power (h2x/cast :float (sql.qp/->honeysql driver arg)) (sql.qp/->honeysql driver power)])

(defmethod sql.qp/->honeysql [:sqlserver :avg]
  [driver [_ _opts field]]
  [:avg [:cast (sql.qp/->honeysql driver field) :float]])

;; https://learn.microsoft.com/en-us/sql/t-sql/functions/approx-percentile-disc-transact-sql
(def ^:private approx-percentile-disc-types
  "The database types `APPROX_PERCENTILE_DISC` can order by. `decimal` and `numeric` are not among them."
  #{"bigint" "bigint identity" "bit" "float" "int" "int identity" "money" "real" "smallint" "smallint identity"
    "smallmoney" "tinyint" "tinyint identity"})

(defmethod sql.qp/->honeysql [:sqlserver :percentile]
  [driver [_ _opts arg p :as clause]]
  (let [expr (sql.qp/->honeysql driver arg)
        p    (sql.qp/->honeysql driver p)]
    (case (lib/percentile-type clause)
      ;; `APPROX_PERCENTILE_DISC` fails for a `decimal` or `numeric` value ("The data types numeric and decimal are
      ;; incompatible in the approx_percentile_disc operator"), so those are ordered as floats, and the result is a
      ;; float. `APPROX_PERCENTILE_CONT` takes them as they are. A value with no database type is cast as well, unless its
      ;; Metabase type is an integer: an expression is often a `numeric`, e.g. an `int` column times the literal `1.5`.
      :discrete   [::h2x/percentile-within-group
                   "APPROX_PERCENTILE_DISC"
                   (h2x/cast-unless-type-in "float" approx-percentile-disc-types :type/Integer expr)
                   p]
      :continuous [::h2x/percentile-within-group "APPROX_PERCENTILE_CONT" expr p])))

(defmethod sql.qp/->honeysql [:sqlserver :median]
  [driver [_ opts arg]]
  (sql.qp/->honeysql driver [:percentile opts arg 0.5]))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *compared-field-options*
  "This variable is set to the options of the field we are comparing
  (presumably in a filter)."
  nil)

(defn- timezoneless-comparison?
  "Returns if we are currently comparing a timezoneless data type."
  []
  (contains? #{:type/DateTime :type/Time} (:base-type *compared-field-options*)))

;; For some strange reason, comparing a datetime or datetime2 column
;; against a Java LocaDateTime object sometimes doesn't work (see
;; [[metabase.driver.sqlserver-test/filter-by-datetime-fields-test]]).
;; Instead of this, we format a string which SQL Server then parses. Ugly.

(defn- format-without-trailing-zeros
  "Since there is no pattern for fractional seconds that produces a variable
  number of digits, we remove any trailing zeros. The resulting string then
  can be parsed as any data type supporting the required precision. (E.g.,
  datetime support 3 fractional digits, datetime2 supports 7. If we read a
  datetime value and then send back as a filter value, it will be formatted
  with 7 fractional digits and then the zeros get removed so that SQL Server
  can parse the result as a datetime value.)"
  [value  ^DateTimeFormatter formatter]
  (-> (.format formatter value)
      (str/replace #"\.?0*$" "")))

(def ^:private ^DateTimeFormatter time-format
  (DateTimeFormatter/ofPattern "HH:mm:ss.SSSSSSS"))

(defmethod sql.qp/->honeysql [:sqlserver OffsetTime]
  [_driver t]
  (cond-> t
    (timezoneless-comparison?) (format-without-trailing-zeros time-format)))

(def ^:private ^DateTimeFormatter datetime-format
  (DateTimeFormatter/ofPattern "y-MM-dd HH:mm:ss.SSSSSSS"))

(doseq [c [OffsetDateTime ZonedDateTime]]
  (defmethod sql.qp/->honeysql [:sqlserver c]
    [_driver t]
    (cond-> t
      (timezoneless-comparison?) (format-without-trailing-zeros datetime-format))))

;;; this is a psuedo-MBQL clause to signify that we need to do a cast, see the code below where we add it for an
;;; explanation.
(defmethod sql.qp/->honeysql [:sqlserver ::cast]
  [driver [_tag _opts expr database-type]]
  (h2x/maybe-cast database-type (sql.qp/->honeysql driver expr)))

(doseq [op [:= :!= :< :<= :> :>= :between]]
  (defmethod sql.qp/->honeysql [:sqlserver op]
    [driver [_tag opts field & args :as _clause]]
    (binding [*compared-field-options* (when (and (vector? field)
                                                  (= (get field 0) :field))
                                         (get field 1))]
      ;; We read string literals like `2019-11-05T14:23:46.410` as `datetime2`, which is never going to be `=` to a
      ;; `datetime` (etc.). Wrap all args after the first in temporal filters in a cast() to the same type as the first
      ;; arg so filters work correctly. Do this before we fully compile to Honey SQL so we can still use the parent
      ;; method to take care of things like `[:= <string> <expr>]` generating `WHERE <string> = ? AND <string> IS NOT
      ;; NULL` for us.
      (let [clause (into [op opts field]
                         ;; we're compiling this ahead of time and throwing out the compiled value to make it easier to
                         ;; get the real database type of the expression... maybe when we convert this to MBQL 5 we can
                         ;; just use Lib metadata or type calculation functions instead.
                         (or (when-let [field-database-type (h2x/database-type (sql.qp/->honeysql driver field))]
                               (when (#{"datetime" "datetime2" "datetimeoffset" "smalldatetime"} field-database-type)
                                 (map (fn [expr]
                                        ;; Do not cast nil arguments to enable transformation to IS NULL.
                                        (if (some? (driver-api/match-one expr
                                                     [_ (_opts :guard :lib/uuid) val & _] val
                                                     [_ val & _] val))
                                          [::cast {} expr field-database-type]
                                          expr)))))
                             identity)
                         args)]
        ((get-method sql.qp/->honeysql [:sql op]) driver clause)))))

(defmethod sql.qp/->honeysql [:sqlserver ::sql.qp/cast-to-text]
  [driver [_ _opts expr]]
  (sql.qp/->honeysql driver [::sql.qp/cast {} expr "varchar(256)"]))
;; This is used to wrap comparison expressions (e.g. [:> field1 field2]) in a case statement as
;; SQL server does not have a boolean data type. See #53805 for more details.
(defmethod sql.qp/->honeysql [:sqlserver ::sql.qp/wrap-in-case]
  [driver [_tag _opts expr]]
  [:case (sql.qp/->honeysql driver expr) [:inline 1] :else [:inline 0]])

(defmethod driver/db-default-timezone :sqlserver
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^java.sql.Connection conn]
     (with-open [stmt (.prepareStatement conn "SELECT sysdatetimeoffset();")
                 rset (.executeQuery stmt)]
       (when (.next rset)
         (when-let [offset-date-time (.getObject rset 1 java.time.OffsetDateTime)]
           (t/zone-offset offset-date-time)))))))

(defmethod sql.qp/current-datetime-honeysql-form :sqlserver
  [_]
  (h2x/with-database-type-info :%getdate "datetime"))

(defmethod sql-jdbc.sync/excluded-schemas :sqlserver
  [_]
  #{"sys" "INFORMATION_SCHEMA"})

;; From the dox:
;;
;; The ORDER BY clause is invalid in views, inline functions, derived tables, subqueries, and common table
;; expressions, unless TOP, OFFSET or FOR XML is also specified.
;;
;; To fix this :
;;
;; - Remove `:order-by` without a corresponding `:limit` inside a `:join` (since it usually doesn't really accomplish
;;   anything anyway; if you really need it you can always specify a limit yourself)
;;
;;   TODO - I'm not actually sure about this. What about a RIGHT JOIN? Postgres at least seems to ignore the ORDER BY
;;   inside a subselect RIGHT JOIN, altho I can imagine other DBMSes actually returning results in that order. I guess
;;   we will see what happens down the road.
;;
;; - Add a max-results `:limit` to source queries if there's not already one

(defn- has-order-by-without-limit? [stage]
  (and (:order-by stage)
       (not (:limit stage))))

(defn- fix-order-bys
  [stages join-source?]
  (let [n (count stages)]
    (vec
     (map-indexed
      (fn [i stage]
        (let [last? (= i (dec n))
              ;; recurse into any joins first — each join's own `:stages` is a fresh derived table
              stage (cond-> stage
                      (:joins stage)
                      (update :joins (fn [joins]
                                       (mapv #(update % :stages fix-order-bys true) joins))))]
          (cond
            ;; last stage of a join = the derived table directly under JOIN → dropping the ORDER BY is fine
            (and last? join-source? (has-order-by-without-limit? stage))
            (dissoc stage :order-by)

            ;; any non-final subquery stage → make the ORDER BY legal by giving it a TOP
            (and (not last?) (has-order-by-without-limit? stage))
            (assoc stage :limit driver-api/absolute-max-results)

            :else stage)))
      stages))))

(defmethod sql.qp/preprocess :sqlserver
  [driver inner-query]
  (let [parent-method (get-method sql.qp/preprocess :sql)]
    (fix-order-bys (parent-method driver inner-query) false)))

;; SQL server only supports setting holdability at the connection level, not the statement level, as per
;; https://docs.microsoft.com/en-us/sql/connect/jdbc/using-holdability?view=sql-server-ver15
;; and
;; https://github.com/microsoft/mssql-jdbc/blob/v9.2.1/src/main/java/com/microsoft/sqlserver/jdbc/SQLServerConnection.java#L5349-L5357
;; an exception is thrown if they do not match, so it's safer to simply NOT try to override it at the statement level,
;; because it's not supported anyway
;; this impl is otherwise the same as the default
(defmethod sql-jdbc.execute/prepared-statement :sqlserver
  [driver ^Connection conn ^String sql params]
  (let [stmt (.prepareStatement conn sql
                                ResultSet/TYPE_FORWARD_ONLY
                                ResultSet/CONCUR_READ_ONLY)]
    (try
      (.setFetchDirection stmt ResultSet/FETCH_FORWARD)
      (sql-jdbc.execute/set-parameters! driver stmt params)
      stmt
      (catch Throwable e
        (.close stmt)
        (throw e)))))

;; similar rationale to prepared-statement above
(defmethod sql-jdbc.execute/statement :sqlserver
  [_ ^Connection conn]
  (let [stmt (.createStatement conn
                               ResultSet/TYPE_FORWARD_ONLY
                               ResultSet/CONCUR_READ_ONLY)]
    (try
      (try
        (.setFetchDirection stmt ResultSet/FETCH_FORWARD)
        (catch Throwable e
          (log/debugf "Error setting statement fetch direction to FETCH_FORWARD: %s" (ex-message e))))
      stmt
      (catch Throwable e
        (.close stmt)
        (throw e)))))

(defmethod sql-jdbc.execute/cancelation-poisons-connection? :sqlserver
  [_driver]
  ;; `.cancel` sends an out-of-band TDS attention packet. Its acknowledgement is not drained before the Connection is
  ;; checked back into the pool, and it surfaces later as `The result set is closed.` while an unrelated query is
  ;; reading rows on the recycled Connection.
  true)

(defmethod sql.qp/inline-value [:sqlserver LocalDate]
  [_ ^LocalDate t]
  ;; datefromparts(year, month, day)
  ;; See https://docs.microsoft.com/en-us/sql/t-sql/functions/datefromparts-transact-sql?view=sql-server-ver15
  (format "DateFromParts(%d, %d, %d)" (.getYear t) (.getMonthValue t) (.getDayOfMonth t)))

(defmethod sql.qp/inline-value [:sqlserver LocalTime]
  [_ ^LocalTime t]
  ;; timefromparts(hour, minute, seconds, fraction, precision)
  ;; See https://docs.microsoft.com/en-us/sql/t-sql/functions/timefromparts-transact-sql?view=sql-server-ver15
  ;; precision = 7 which means the fraction is 100 nanoseconds, smallest supported by SQL Server
  (format "TimeFromParts(%d, %d, %d, %d, 7)" (.getHour t) (.getMinute t) (.getSecond t) (long (/ (.getNano t) 100))))

(defmethod sql.qp/inline-value [:sqlserver OffsetTime]
  [driver t]
  (sql.qp/inline-value driver (t/local-time (t/with-offset-same-instant t (t/zone-offset 0)))))

(defmethod sql.qp/inline-value [:sqlserver OffsetDateTime]
  [_ ^OffsetDateTime t]
  ;; DateTimeOffsetFromParts(year, month, day, hour, minute, seconds, fractions, hour_offset, minute_offset, precision)
  (let [offset-minutes (long (/ (.getTotalSeconds (.getOffset t)) 60))
        hour-offset    (long (/ offset-minutes 60))
        minute-offset  (mod offset-minutes 60)]
    (format "DateTimeOffsetFromParts(%d, %d, %d, %d, %d, %d, %d, %d, %d, 7)"
            (.getYear t) (.getMonthValue t) (.getDayOfMonth t)
            (.getHour t) (.getMinute t) (.getSecond t) (long (/ (.getNano t) 100))
            hour-offset minute-offset)))

(defmethod sql.qp/inline-value [:sqlserver ZonedDateTime]
  [driver t]
  (sql.qp/inline-value driver (t/offset-date-time t)))

(defmethod sql.qp/inline-value [:sqlserver LocalDateTime]
  [_ ^LocalDateTime t]
  ;; DateTime2FromParts(year, month, day, hour, minute, seconds, fractions, precision)
  (format "DateTime2FromParts(%d, %d, %d, %d, %d, %d, %d, 7)"
          (.getYear t) (.getMonthValue t) (.getDayOfMonth t)
          (.getHour t) (.getMinute t) (.getSecond t) (long (/ (.getNano t) 100))))

;; SQL Server doesn't support TIME WITH TIME ZONE so convert OffsetTimes to LocalTimes in UTC. Otherwise SQL Server
;; will try to convert it to a `DATETIMEOFFSET` which of course is not comparable to `TIME` columns
;;
;; TIMEZONE FIXME — does it make sense to convert this to UTC? Shouldn't we convert it to the report timezone? Figure
;; this mystery out
(defmethod sql-jdbc.execute/set-parameter [:sqlserver OffsetTime]
  [driver ps i t]
  (sql-jdbc.execute/set-parameter driver ps i (t/local-time (t/with-offset-same-instant t (t/zone-offset 0)))))

;; Azure Synapse supports the uuid data type, but it errors if you actually pass it a uuid as a parameter.
;; Passing uuids as strings avoids that issue, and normal SQL Server also seems to be fine with this.
(defmethod sql-jdbc.execute/set-parameter [:sqlserver UUID]
  [_ ^PreparedStatement prepared-statement i object]
  (.setObject prepared-statement i (str object)))

(defmethod sql-jdbc.execute/read-column-thunk [:sqlserver java.sql.Types/CHAR]
  [driver ^java.sql.ResultSet rs ^java.sql.ResultSetMetaData rsmeta ^Integer i]
  (condp = (u/lower-case-en (.getColumnTypeName rsmeta i))
    "uniqueidentifier"
    (fn read-column-as-UUID []
      (when-let [s (.getObject rs i)]
        (try
          (UUID/fromString s)
          (catch IllegalArgumentException _
            s))))
    ((get-method sql-jdbc.execute/read-column-thunk [:sql-jdbc java.sql.Types/CHAR]) driver rs rsmeta i)))

;; instead of default `microsoft.sql.DateTimeOffset`
(defmethod sql-jdbc.execute/read-column-thunk [:sqlserver microsoft.sql.Types/DATETIMEOFFSET]
  [_ ^ResultSet rs _ ^Integer i]
  (fn []
    (.getObject rs i OffsetDateTime)))

;; SQL Server doesn't really support boolean types so use bits instead (#11592)
(defmethod driver.sql/->prepared-substitution [:sqlserver Boolean]
  [driver bool]
  (driver.sql/->prepared-substitution driver (if bool 1 0)))

(defmethod sql.params.substitution/->replacement-snippet-info [:sqlserver UUID]
  [_driver this]
  {:replacement-snippet (format "'%s'" (str this))})

(defmethod sql.qp/->integer :sqlserver
  [driver value]
  ;; value can be either string or float
  ;; if it's a float, conversion to float does nothing
  ;; if it's a string, we can't round, so we need to convert to float first
  (h2x/maybe-cast (sql.qp/integer-dbtype driver)
                  [:round (sql.qp/->float driver value) 0]))

(defmethod sql-jdbc/impl-query-canceled? :sqlserver [_ e]
  (= (sql-jdbc/get-sql-state e) "HY008"))

;;; ------------------------------------------------- User Impersonation --------------------------------------------------

(defmethod driver.sql/default-database-role :sqlserver
  [_driver database]
  ;; Use a "role" (sqlserver user) if it exists. Do not fall back to the user
  ;; field automatically, as it represents the login user which may not be a
  ;; valid database user for impersonation (see issue #60665).
  (:role (driver.conn/effective-details database)))

(def ^{:arglists '([conn s])} memoized-quote-string-literal
  "Call quotename(?, '''') on SQL Server to quote a string literal, and escape any embedded single quotes, for use
  with [[sql-jdbc/set-role-statement]] below; presumably this should never change so use a bounded cache to avoid the
  overhead of calling this on every query."
  (memoize/bounded
   (-> (fn [conn s]
         (:s (next.jdbc/execute-one! conn ["SELECT quotename(?, '''') AS s;" s])))
       (vary-meta assoc :clojure.core.memoize/args-fn (fn [[_conn s]] s)))))

(defmethod sql-jdbc/set-role-statement :sqlserver
  [_driver conn role]
  ;; REVERT to handle the case where the users role attribute has changed
  (format "REVERT; EXECUTE AS USER = %s;" (memoized-quote-string-literal conn role)))

(defmethod sql-jdbc/impl-table-known-to-not-exist? :sqlserver
  [_ e]
  (= (sql-jdbc/get-sql-state e) "S0002"))

(defmethod driver/insert-col->val [:sqlserver :jsonl-file]
  [_driver _ _column-def value]
  (if (boolean? value)
    (if value 1 0)
    value))

(defmethod driver/compile-transform :sqlserver
  [driver {:keys [query output-table]}]
  (let [{sql-query :query sql-params :params} query
        ^String table-name (first (sql.qp/format-honeysql driver (keyword output-table)))
        modified-sql (sql-tools/add-into-clause driver sql-query table-name)]
    [modified-sql sql-params]))

(defmethod driver/temp-table-name :sqlserver
  [_driver]
  (str "#mb_test_" (str/replace (str (random-uuid)) "-" "")))

(defmethod driver/compile-create-temp-table :sqlserver
  [driver {:keys [table query]}]
  (let [{sql-query :query sql-params :params} query
        ^String table-name (first (sql.qp/format-honeysql driver (keyword table)))]
    [(sql-tools/add-into-clause driver sql-query table-name) sql-params]))

(defmethod driver/do-with-test-connection :sqlserver
  [driver database f]
  ((get-method driver/do-with-test-connection :sql-jdbc)
   driver
   database
   (fn [^Connection conn]
     (let [^ISQLServerConnection sqlserver-conn (.unwrap conn ISQLServerConnection)
           prepare-method                        (.getPrepareMethod sqlserver-conn)]
       (.setPrepareMethod sqlserver-conn "scopeTempTablesToConnection")
       (try
         (f conn)
         (finally
           (.setPrepareMethod sqlserver-conn prepare-method)))))))

(defmethod driver/compile-insert :sqlserver
  [driver {:keys [query output-table]}]
  (let [{sql-query :query sql-params :params} query
        ^String table-name (first (sql.qp/format-honeysql driver (keyword output-table)))]
    [(sql-tools/add-insert-clause driver sql-query table-name) sql-params]))

(defmethod driver/run-transform! [:sqlserver :table-incremental]
  [driver transform-details opts]
  ;; SQL Server has no row-valued `IN (...)`, so the shared `:sql` merge can't express a composite-key
  ;; delete the default way. Ask it to use a correlated `EXISTS` instead by threading `:delete-strategy`
  ;; through `merge-opts`; only inject it when a merge is actually happening (leave append/create alone).
  (let [opts (cond-> opts
               (:merge opts) (assoc-in [:merge :delete-strategy] :exists))]
    ((get-method driver/run-transform! [:sql :table-incremental]) driver transform-details opts)))

(defmethod driver/table-exists? :sqlserver
  [driver database {:keys [schema name] :as _table}]
  (sql-jdbc.execute/do-with-connection-with-options
   driver
   database
   nil
   (fn [^Connection conn]
     (let [^DatabaseMetaData metadata (.getMetaData conn)
           ;; SQL Server doesn't have a special escape method, but we should still handle nil
           schema-name (some->> schema (driver/escape-entity-name-for-metadata driver))
           table-name (some->> name (driver/escape-entity-name-for-metadata driver))
           ;; SQL Server uses the database name from the connection, not as a parameter
           db-name nil]
       (with-open [rs (.getTables metadata db-name schema-name table-name (into-array String ["TABLE"]))]
         (.next rs))))))

(defmethod driver/create-schema-if-needed! :sqlserver
  [driver conn-spec schema]
  (let [sql [[(format "IF NOT EXISTS (SELECT * FROM sys.schemas WHERE name = %s) EXEC('CREATE SCHEMA %s;');"
                      (sql.u/quote-literal schema :ansi)
                      (sql.u/escape-sql (quote-schema schema) :ansi))]]]
    (driver/execute-raw-queries! driver conn-spec sql)))

(defmethod driver/rename-table! :sqlserver
  [_driver db-id old-table-name new-table-name]
  (jdbc/with-db-transaction [conn (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))]
    (with-open [stmt (.createStatement ^java.sql.Connection (:connection conn))]
      (let [sql (format "EXEC sp_rename %s, %s;"
                        (sql.u/quote-literal (name old-table-name) :ansi)
                        (sql.u/quote-literal (name new-table-name) :ansi))]
        (.execute stmt sql)))))

(defmethod driver/table-name-length-limit :sqlserver
  [_driver]
  ;; https://learn.microsoft.com/en-us/previous-versions/sql/sql-server-2008-r2/ms191240(v=sql.105)#sysname
  128)

(defmethod sql-jdbc/drop-index-sql :sqlserver [_ schema table-name index-name]
  (let [{quote-identifier :quote} (sql/get-dialect :sqlserver)]
    (format "DROP INDEX %s ON %s" (quote-identifier (name index-name))
            (if schema
              (str (quote-identifier (name schema)) "." (quote-identifier (name table-name)))
              (quote-identifier (name table-name))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Workspace Isolation                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- existing-workspace-principals
  "Descriptions of the login, database user and schema named like the workspace's that already exist, such as
  `login \"ws_user\"`. Empty when none do."
  [^Connection conn username schema-name]
  (with-open [stmt (.prepareStatement conn (str "SELECT "
                                                "(SELECT COUNT(*) FROM master.sys.server_principals WHERE name = ?) AS login_count, "
                                                "(SELECT COUNT(*) FROM sys.database_principals WHERE name = ?) AS user_count, "
                                                "(SELECT COUNT(*) FROM sys.schemas WHERE name = ?) AS schema_count"))]
    (.setString stmt 1 username)
    (.setString stmt 2 username)
    (.setString stmt 3 schema-name)
    (with-open [rs (.executeQuery stmt)]
      (.next rs)
      (cond-> []
        (pos? (.getInt rs "login_count"))  (conj (str "login " (quote-field username)))
        (pos? (.getInt rs "user_count"))   (conj (str "database user " (quote-field username)))
        (pos? (.getInt rs "schema_count")) (conj (str "schema " (quote-schema schema-name)))))))

(defn- admin-session-permissions
  "Whether the admin connection's login can see every session (`:view-sessions?`) and end another login's session
  (`:end-sessions?`), with the login's name as QUOTENAME gives it (`:login`). Teardown reads sys.dm_exec_sessions,
  which shows a login only its own sessions unless it has VIEW SERVER PERFORMANCE STATE on SQL Server 2022 and later,
  or VIEW SERVER STATE before 2022. VIEW SERVER STATE implies VIEW SERVER PERFORMANCE STATE. HAS_PERMS_BY_NAME
  returns NULL for a permission that the server does not know, so before 2022 the check falls back to VIEW SERVER
  STATE. KILL needs ALTER ANY CONNECTION. A sysadmin has both."
  [^Connection conn]
  (with-open [stmt (.createStatement conn)
              rs   (.executeQuery stmt (str "SELECT QUOTENAME(SUSER_SNAME()) AS login, "
                                            "COALESCE(HAS_PERMS_BY_NAME(NULL, NULL, 'VIEW SERVER PERFORMANCE STATE'), "
                                            "HAS_PERMS_BY_NAME(NULL, NULL, 'VIEW SERVER STATE')) AS view_sessions, "
                                            "HAS_PERMS_BY_NAME(NULL, NULL, 'ALTER ANY CONNECTION') AS end_sessions"))]
    (.next rs)
    {:login          (.getString rs "login")
     :view-sessions? (= 1 (.getInt rs "view_sessions"))
     :end-sessions?  (= 1 (.getInt rs "end_sessions"))}))

(defn- check-admin-can-end-sessions!
  "Throws a 412 unless the admin connection's login, described by `permissions` from [[admin-session-permissions]], can
  see and end the workspace user's sessions. Teardown ends them: ALTER LOGIN DISABLE leaves open sessions connected,
  and a session that holds a lock makes the drops wait. An idle session makes DROP LOGIN fail."
  [{:keys [login view-sessions? end-sessions?]}]
  (let [missing (cond-> []
                  (not view-sessions?) (conj "VIEW SERVER STATE")
                  (not end-sessions?)  (conj "ALTER ANY CONNECTION"))]
    (when (seq missing)
      (throw (ex-info (format (str "The admin connection's login %s lacks %s, which it needs to see and end the workspace "
                                   "user's sessions when it removes the workspace. Have an administrator run `USE master; %s` "
                                   "and retry.")
                              login
                              (str/join " and " missing)
                              (str/join " " (map #(format "GRANT %s TO %s;" % login) missing)))
                      {:status-code 412, :workspace/cleanup? false})))))

(defn- workspace-exists-error
  "The 409 for a login, user or schema that init found already there, described by `found`. That object may belong to
  another workspace, so the caller must not tear down the workspace that init was provisioning: see
  `:workspace/cleanup?` in [[driver/init-workspace-isolation!]]."
  [found cause]
  (ex-info (str found " It may belong to another workspace, so it was left unchanged. Drop it by hand, or deprovision the"
                " workspace that owns it, then provision again.")
           {:status-code 409, :workspace/cleanup? false}
           cause))

(def ^:private duplicate-object-error-codes
  "SQL Server error numbers for creating a login (15025), a database user (15023) or a schema (2714) whose name is
  taken. SQL Server raises them whoever created the object. Init checks for these objects first, so during init one of
  these errors means that the object was created after the check."
  #{15025 15023 2714})

(defn- workspace-init-sqls
  "The batch that creates the workspace's login, database user and schema, grants the user access to that schema,
  and grants the user CREATE TABLE in the database. No statement uses IF NOT EXISTS: if another session creates one of
  these objects between the existence check and this batch, the batch fails."
  [username password schema-name]
  (let [quoted-user   (quote-field username)
        quoted-schema (quote-schema schema-name)]
    [(format "CREATE LOGIN %s WITH PASSWORD = N'%s'" quoted-user (sql.u/escape-sql password :ansi))
     (format "CREATE USER %s FOR LOGIN %s" quoted-user quoted-user)
     ;; CREATE SCHEMA must be the only statement in its T-SQL batch
     (format "EXEC('CREATE SCHEMA %s')" quoted-schema)
     ;; Least-privilege grant on the workspace's own schema (vs. the old GRANT
     ;; CONTROL, dropping EXECUTE, VIEW DEFINITION, REFERENCES, and re-grant rights):
     ;;   ALTER  - create/drop/sp_rename objects in the schema
     ;;   SELECT, INSERT, UPDATE, DELETE - full DML (SQL Server, unlike Postgres,
     ;;            does not confer DML from ALTER/ownership, so grant it explicitly)
     (format "GRANT ALTER, SELECT, INSERT, UPDATE, DELETE ON SCHEMA::%s TO %s" quoted-schema quoted-user)
     ;; db-level CREATE TABLE: SELECT INTO (transform materialization) needs it too
     (format "GRANT CREATE TABLE TO %s" quoted-user)]))

(defn- init-error
  "`t`, from init before its transaction began to commit, marked so the caller does not tear the workspace down. Init
  creates nothing before its transaction, and the transaction rolls back in full: CREATE LOGIN takes part in the
  transaction like the database-level statements. A teardown could drop a login, user or schema of the same name that
  another workspace owns."
  [t]
  (if (contains? (ex-data t) :workspace/cleanup?)
    t
    (ex-info (ex-message t) (assoc (ex-data t) :workspace/cleanup? false) t)))

(defmethod driver/init-workspace-isolation! :sqlserver
  [driver database workspace]
  (let [schema-name      (:schema workspace)
        {:keys [user password]} (:database_details workspace)
        escaped-password (sql.u/escape-sql password :ansi)
        ;; set just before COMMIT: from then on the transaction may have committed, and its objects need the teardown
        committing?      (volatile! false)]
    (try
      ;; SQL Server: create login (server level), then user (database level), then schema
      (sql-jdbc.execute/do-with-connection-with-options
       driver (driver.u/ensure-lib-database database) {:write? true}
       (fn [^Connection conn]
         (check-admin-can-end-sessions! (admin-session-permissions conn))
         ;; The names are deterministic from the workspace id, so a login, user or schema of the same name may belong
         ;; to another workspace, such as one restored from the same backup. Adopting it would hand that workspace's
         ;; objects and grants to this one, and tearing this one down would drop them.
         (let [existing (existing-workspace-principals conn user schema-name)]
           (when (seq existing)
             (throw (workspace-exists-error (str "SQL Server already has a " (str/join ", " existing) ".") nil))))
         ;; one transaction, so a failed init leaves nothing behind
         (.setAutoCommit conn false)
         (try
           (with-open [^Statement stmt (.createStatement conn)]
             (doseq [sql (workspace-init-sqls user password schema-name)]
               (.addBatch stmt ^String sql))
             (.executeBatch stmt))
           (vreset! committing? true)
           (.commit conn)
           (catch Throwable t
             ;; Restore autocommit only after a rollback that succeeded: JDBC commits an open transaction when autocommit
             ;; is turned back on, which would keep whatever part of the batch succeeded. A failed rollback or reset
             ;; must not replace the error that caused it, and leaves the connection in a state the pool cannot be
             ;; trusted to reset, so it is discarded. The reset error is attached to the scrubbed error as suppressed:
             ;; scrubbing builds new exceptions and copies no suppressed ones.
             (let [reset-error (try
                                 (.rollback conn)
                                 (.setAutoCommit conn true)
                                 nil
                                 (catch Throwable reset-error
                                   (sql-jdbc.conn/discard-pooled-connection! conn)
                                   reset-error))
                   t           (driver.u/batch-exception t)
                   scrubbed    (driver.u/scrub-exceptions t [password escaped-password])]
               (when reset-error
                 (.addSuppressed ^Throwable scrubbed (driver.u/scrub-exceptions reset-error [password escaped-password])))
               (if (and (instance? java.sql.SQLException t)
                        (duplicate-object-error-codes (.getErrorCode ^java.sql.SQLException t)))
                 (throw (workspace-exists-error (ex-message scrubbed) scrubbed))
                 (throw scrubbed)))))
         (.setAutoCommit conn true)))
      (catch Throwable t
        (throw (if @committing? t (init-error t)))))
    nil))

(def ^:private workspace-lock-timeout-ms
  "The most milliseconds a workspace teardown, grant or revoke statement waits for a lock that another session holds,
  such as a session of a login other than the workspace user's on one of the workspace's tables."
  30000)

(defn- call-with-workspace-lock-timeout
  "Calls `(f stmt)` with a statement of `conn` whose session waits for a lock at most [[workspace-lock-timeout-ms]], and
  returns what `f` returns. Afterwards the lock timeout is reset to -1, the value every connection starts with, which
  waits without a bound. A failed reset discards the connection, and is attached as suppressed to an error of `f`, or
  logged."
  [^Connection conn f]
  (with-open [^Statement stmt (.createStatement conn)]
    ;; SET LOCK_TIMEOUT lasts for the session, and the connection returns to the pool
    (.execute stmt (format "SET LOCK_TIMEOUT %d" workspace-lock-timeout-ms))
    (let [[result ^Throwable error] (try
                                      [(f stmt) nil]
                                      (catch Throwable t
                                        [nil t]))]
      (try
        (.execute stmt "SET LOCK_TIMEOUT -1")
        (catch Throwable reset-error
          ;; the pool cannot be trusted to reset the lock timeout of this connection
          (sql-jdbc.conn/discard-pooled-connection! conn)
          (if error
            (.addSuppressed error reset-error)
            (log/warn reset-error "Could not reset the lock timeout of a workspace connection, so it was discarded"))))
      (when error
        (throw error))
      result)))

(defn- lock-timeout-error
  "`e`, or a 409 with `message` when `e` is a lock timeout (error 1222), which the caller can retry."
  ^Throwable [^Throwable e message]
  (if (and (instance? java.sql.SQLException e)
           (= 1222 (.getErrorCode ^java.sql.SQLException e)))
    (ex-info message {:status-code 409} e)
    e))

(defn- execute-workspace-batch!
  "Runs `sqls` on `stmt` as one batch. A failure throws the error of the statement that failed, and a lock timeout a 409
  with `lock-message`. A lock timeout ends its own statement only: SQL Server runs the statements after it."
  [^Statement stmt sqls lock-message]
  (doseq [^String sql sqls]
    (.addBatch stmt sql))
  (try
    (.executeBatch stmt)
    (catch Throwable t
      (throw (lock-timeout-error (driver.u/batch-exception t) lock-message)))))

(defn- bracket
  "`identifier` in brackets, with each `]` in it doubled, as QUOTENAME does: a statement that holds it runs whatever
  the session's QUOTED_IDENTIFIER setting, and a name such as `*` stays a name."
  [identifier]
  (str "[" (str/replace identifier "]" "]]") "]"))

(defn- teardown-error
  "The error that teardown throws for `errors`, the errors of its failed statements in the order they ran: the first
  one, with each later one attached as suppressed. A first error of 1222, a lock timeout, becomes a 409 the caller can
  retry."
  ^Throwable [[^java.sql.SQLException first-error & later-errors]]
  (let [error (lock-timeout-error first-error
                                  (str "Another session holds a lock that removing this workspace needs, such as a "
                                       "session on one of its tables. Retry once that session ends."))]
    (doseq [^Throwable later-error later-errors]
      (.addSuppressed error later-error))
    error))

(defmethod driver/destroy-workspace-isolation! :sqlserver
  [driver database workspace]
  (let [schema-name      (:schema workspace)
        username         (-> workspace :database_details :user)
        escaped-schema   (sql.u/escape-sql schema-name :ansi)
        escaped-username (sql.u/escape-sql username :ansi)
        quoted-schema    (quote-schema schema-name)
        quoted-user      (quote-field username)
        steps            [;; Disable the login and kill its sessions before any drop: a session of the workspace user
                          ;; could hold a lock on one of its tables, and the drops would wait on it.
                          [:disable-login
                           (format "IF EXISTS (SELECT * FROM master.sys.server_principals WHERE name = '%s') ALTER LOGIN %s DISABLE"
                                   escaped-username quoted-user)]
                          [:kill-sessions
                           (format (str "DECLARE @kill_sessions_sql NVARCHAR(MAX) = ''; "
                                        "SELECT @kill_sessions_sql += 'KILL ' + CAST(session_id AS VARCHAR(10)) + '; ' "
                                        "FROM sys.dm_exec_sessions WHERE login_name = '%s'; "
                                        "EXEC sp_executesql @kill_sessions_sql")
                                   escaped-username)]
                          ;; Table names come from the warehouse. QUOTENAME puts each schema name and table name in
                          ;; brackets and escapes any `]` in it.
                          [:drop-tables
                           (format (str "DECLARE @drop_tables_sql NVARCHAR(MAX) = ''; "
                                        "SELECT @drop_tables_sql += 'DROP TABLE ' + QUOTENAME(SCHEMA_NAME(schema_id)) + '.' + QUOTENAME(name) + '; ' "
                                        "FROM sys.tables WHERE schema_id = SCHEMA_ID('%s'); "
                                        "EXEC sp_executesql @drop_tables_sql")
                                   escaped-schema)]
                          [:drop-schema
                           (format "IF EXISTS (SELECT * FROM sys.schemas WHERE name = '%s') DROP SCHEMA %s"
                                   escaped-schema quoted-schema)]
                          [:drop-user
                           (format "IF EXISTS (SELECT * FROM sys.database_principals WHERE name = '%s') DROP USER %s"
                                   escaped-username quoted-user)]
                          [:drop-login
                           (format "IF EXISTS (SELECT * FROM master.sys.server_principals WHERE name = '%s') DROP LOGIN %s"
                                   escaped-username quoted-user)]]]
    (sql-jdbc.execute/do-with-connection-with-options
     driver (driver.u/ensure-lib-database database) {:write? true}
     (fn [^Connection conn]
       (call-with-workspace-lock-timeout
        conn
        (fn [^Statement stmt]
          ;; One statement at a time, not a batch, so that each error is that of the statement that failed. A failed
          ;; statement does not stop the ones after it: the user and the login are dropped whenever SQL Server allows
          ;; it. A user that owns no securable can be dropped while its schema stays, and a login can be dropped while a
          ;; user is mapped to it. DROP SCHEMA is skipped after DROP TABLE fails, such as on a lock timeout (1222): a
          ;; schema that holds a table cannot be dropped. The schema stays when it holds an object that no statement
          ;; drops, such as a sequence.
          (let [{:keys [errors]} (reduce (fn [{:keys [failed] :as result} [step ^String sql]]
                                           (if (and (= :drop-schema step) (contains? failed :drop-tables))
                                             result
                                             (try
                                               (.execute stmt sql)
                                               result
                                               (catch java.sql.SQLException e
                                                 (-> result
                                                     (update :failed conj step)
                                                     (update :errors conj e))))))
                                         {:failed #{}, :errors []}
                                         steps)]
            (when (seq errors)
              (throw (teardown-error errors))))))))
    nil))

(defmethod driver/grant-workspace-read-access! :sqlserver
  [driver database workspace schemas]
  (let [username (-> workspace :database_details :user)
        db-name  (:db (:details database))]
    (when-not username
      (throw (ex-info (tru "Cannot grant workspace read access. Workspace details have no read user — initialization may have failed. Re-run workspace initialization and retry.")
                      {:workspace-id (:id workspace) :step :grant})))
    (when (str/blank? db-name)
      (throw (ex-info (tru "Cannot grant workspace read access. SQL Server connection details must include a ''db'' (database name). Set it in the database connection and retry.")
                      {:database-id (:id database) :step :grant})))
    ;; SQL Server connection is bound to one DB (`:db` in details). Per-schema
    ;; grant: SELECT on the schema covers existing + future objects within it.
    (doseq [schema schemas]
      (when (str/blank? schema)
        (throw (ex-info (tru "Cannot grant workspace read access. Input schema name is blank. Remove the blank entry from the workspace input schemas and retry.")
                        {:database-id (:id database) :step :grant}))))
    (sql-jdbc.execute/do-with-connection-with-options
     driver (driver.u/ensure-lib-database database) {:write? true}
     (fn [^Connection conn]
       (call-with-workspace-lock-timeout
        conn
        (fn [^Statement stmt]
          (execute-workspace-batch!
           stmt
           (for [schema schemas]
             (format "GRANT SELECT ON SCHEMA::%s TO %s" (bracket schema) (bracket username)))
           (str "Another session holds a lock that the grant needs, such as a session that changes permissions on a "
                "schema to add. The grants of the other schemas ran and stay. Retry once that session ends."))))))
    nil))

(def ^:private workspace-read-permissions-sql
  "The permissions of a database user, by name, that can read a schema: on a schema or an object, and the database-wide
  ones [[workspace-read-permissions]] lists."
  (str "SELECT p.class, p.permission_name, p.state, "
       "       COALESCE(s.name, os.name) AS schema_name, o.name AS object_name, "
       "       USER_NAME(p.grantor_principal_id) AS grantor, "
       "       pr.name AS principal_name, pr.type AS principal_type "
       "FROM sys.database_permissions p "
       "LEFT JOIN sys.database_principals pr ON p.class = 4 AND pr.principal_id = p.major_id "
       "LEFT JOIN sys.schemas s ON p.class = 3 AND s.schema_id = p.major_id "
       "LEFT JOIN sys.objects o ON p.class = 1 AND o.object_id = p.major_id "
       "LEFT JOIN sys.schemas os ON os.schema_id = o.schema_id "
       "WHERE p.grantee_principal_id = DATABASE_PRINCIPAL_ID(?) "
       "  AND p.state IN ('G', 'W') "
       "  AND (p.class IN (1, 3) "
       "       OR (p.class = 0 AND p.permission_name IN ('SELECT', 'EXECUTE', 'CONTROL')) "
       "       OR (p.class = 4 AND p.permission_name IN ('IMPERSONATE', 'CONTROL')))"))

(defn- workspace-read-permissions
  "The distinct permissions the database user `username` holds, from any grantor, that read a schema in `schemas`. Each
  is `{:sql :grantor :revoke?}`: `:sql` is the REVOKE that takes it away, `:grantor` the database user who must run it,
  and `:revoke?` is false for one that a remove reports and does not revoke. They are:

  - every permission on the schema, or on an object or a column in it; a REVOKE on an object also takes the same
    grantor's column permissions on it;
  - when one of `schemas` exists, the ones that read every schema: SELECT or EXECUTE on the whole database, and, not
    revoked, CONTROL on the whole database, and IMPERSONATE or CONTROL on a database user or role, through which the
    user reads what that user or role reads.

  `schemas` match the catalog's names as SQL Server resolves names, under the database's collation, so a name in
  another letter case finds its schema. A schema that no longer exists, or one the user holds nothing on, gets none. A
  permission granted WITH GRANT OPTION needs CASCADE."
  [conn username schemas]
  (when (seq schemas)
    (let [existing (into #{} (map :name)
                         (jdbc/query conn (into [(str "SELECT name FROM sys.schemas WHERE name IN ("
                                                      (str/join ", " (repeat (count schemas) "?")) ")")]
                                                schemas)))
          rows     (when (seq existing)
                     (jdbc/query conn [workspace-read-permissions-sql username]))]
      (distinct
       (for [{:keys [class permission_name state schema_name object_name grantor principal_name principal_type]} rows
             ;; a database-wide permission reads every schema, so it counts once a removed schema exists
             :when (or (contains? #{0 4} class) (contains? existing schema_name))]
         {:sql     (format "REVOKE %s%s FROM %s%s"
                           permission_name
                           (cond
                             (= 0 class)   ""
                             (= 4 class)   (str (case principal_type "R" " ON ROLE::" "A" " ON APPLICATION ROLE::" " ON USER::")
                                                (bracket principal_name))
                             object_name   (str " ON OBJECT::" (bracket schema_name) "." (bracket object_name))
                             :else         (str " ON SCHEMA::" (bracket schema_name)))
                           (bracket username)
                           (if (= "W" state) " CASCADE" ""))
          :grantor grantor
          :revoke? (not (or (and (= 0 class) (= "CONTROL" permission_name)) (= 4 class)))})))))

(defn- left-permissions-error
  "The 412 for the permissions `left` that the database user `username` still holds after the revoke, from
  [[workspace-read-permissions]]."
  [username left]
  (let [{survived true, kept false} (group-by :revoke? left)
        statements                  (fn [permissions]
                                      (str/join "; " (for [{:keys [grantor sql]} permissions]
                                                       (str "as " (bracket grantor) ": " sql))))]
    (ex-info (str/join
              " "
              (cond-> [(format (str "Workspace user %s may still read a schema to remove. This login revoked the "
                                    "permissions it could, and those revokes stay.")
                               (bracket username))]
                (seq survived)
                (conj (format "Other users granted these, and this login cannot revoke them: %s."
                              (statements survived)))
                (seq kept)
                (conj (format (str "These let the workspace user control the whole database, act as another database "
                                   "user, or control a role, which may read the schema; a remove does not take them "
                                   "away: %s.")
                              (statements kept)))
                :always
                (conj (str "To finish the remove, have each grantor run its statement, then retry. To keep the schema, "
                           "add it again."))))
             {:status-code 412, :user username})))

(defmethod driver/revoke-workspace-read-access! :sqlserver
  [driver database workspace schemas]
  (let [username (-> workspace :database_details :user)]
    (sql-jdbc.execute/do-with-connection-with-options
     driver (driver.u/ensure-lib-database database) {:write? true}
     (fn [^Connection conn]
       (let [spec {:connection conn}]
         (call-with-workspace-lock-timeout
          conn
          (fn [^Statement stmt]
            (execute-workspace-batch!
             stmt
             (keep #(when (:revoke? %) (:sql %)) (workspace-read-permissions spec username schemas))
             (str "Another session holds a lock that the revoke needs, such as a session on a table in a schema to "
                  "remove. The other revokes ran and stay. Retry once that session ends."))))
         ;; a permission that survived its REVOKE, such as one another grantor made, throws rather than report a schema
         ;; removed that the user can still read
         (when-let [left (seq (workspace-read-permissions spec username schemas))]
           (throw (left-permissions-error username left))))))
    nil))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Indexes (Index Manager)                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod driver/supported-index-methods :sqlserver
  [_driver _database]
  ;; Both rowstore kinds are B-tree, so both take UNIQUE and per-column ASC/DESC. Columnstore/XML/spatial are niche
  ;; and left out.
  (let [fields [driver.common/index-name-field
                (assoc driver.common/index-columns-field :directions true)
                driver.common/index-unique-field]]
    {:nonclustered {:lifecycle    :standalone
                    :display-name (deferred-tru "Nonclustered")
                    :fields       fields}
     :clustered    {:lifecycle    :standalone
                    :display-name (deferred-tru "Clustered")
                    :fields       fields}}))

(defn- index-column-sql
  "Quote one indexed column, appending its `ASC`/`DESC` direction when set."
  [{col-name :name :keys [direction]}]
  (cond-> (quote-field col-name)
    direction (str " " (u/upper-case-en (name direction)))))

(defn- create-index-sql
  [schema table {index-name :name, :keys [kind columns unique]}]
  (let [target (apply sql.u/quote-name :sqlserver :table (if (not-empty schema) [schema table] [table]))
        cols   (str/join ", " (map index-column-sql columns))]
    (format "CREATE %s%s INDEX %s ON %s (%s)"
            (if unique "UNIQUE " "")
            (if (= kind :clustered) "CLUSTERED" "NONCLUSTERED")
            (quote-field index-name)
            target
            cols)))

(defn- sql-string-literal
  "A SQL Server `N'...'` string literal for trusted `s`, escaping embedded quotes."
  [s]
  (str "N" (sql.u/quote-literal s :ansi)))

(defmethod driver/compile-create-index :sqlserver
  [_driver schema table {index-name :name, :keys [if-not-exists] :as structured}]
  (let [create (create-index-sql schema table structured)]
    (if-not if-not-exists
      [[create]]
      ;; SQL Server has no `CREATE INDEX IF NOT EXISTS`, so guard the create with a T-SQL `IF NOT EXISTS (...)` that
      ;; runs it only when no index of this name exists on the table.
      (let [target (apply sql.u/quote-name :sqlserver :table (if (not-empty schema) [schema table] [table]))]
        [[(format "IF NOT EXISTS (SELECT 1 FROM sys.indexes WHERE name = %s AND object_id = OBJECT_ID(%s)) %s"
                  (sql-string-literal index-name)
                  (sql-string-literal target)
                  create)]]))))

(defn- bit->bool
  "JDBC may hand back a SQL Server `bit` as a Boolean or a 0/1 number; normalize either to a boolean."
  [v]
  (if (number? v) (not (zero? v)) (boolean v)))

(defn- index-rows->index
  "Collapse one index's per-column `sys.index_columns` rows (key columns first, then INCLUDE columns) into an index map."
  [rows]
  (let [{:keys [index_name index_type is_unique is_primary is_disabled filter_definition]} (first rows)]
    {:name              index_name
     :kind              (if (= index_type "CLUSTERED") :clustered :nonclustered)
     :access-method     (some-> index_type u/lower-case-en)
     :is-unique         (bit->bool is_unique)
     :is-primary        (bit->bool is_primary)
     :is-valid          (not (bit->bool is_disabled))
     :key-columns       (->> rows (remove (comp bit->bool :is_included)) (mapv :column_name))
     :include-columns   (->> rows (filter (comp bit->bool :is_included)) (mapv :column_name))
     :partial-predicate filter_definition
     :definition        nil}))

;; Only rowstore clustered (`type` 1) and nonclustered (2) indexes are reported; heaps, columnstore, XML, and spatial
;; are skipped. A missing table makes `OBJECT_ID` return NULL, so the predicate matches nothing and fetch returns [].
(defmethod driver/fetch-table-indexes :sqlserver
  [_driver database schema table]
  (let [qualified (apply sql.u/quote-name :sqlserver :table (if (not-empty schema) [schema table] [table]))]
    (->> (jdbc/query
          (sql-jdbc.conn/db->pooled-connection-spec database)
          ["SELECT i.name AS index_name, i.type_desc AS index_type, i.is_unique, i.is_primary_key AS is_primary,
                   i.is_disabled, i.filter_definition, c.name AS column_name,
                   ic.is_included_column AS is_included, ic.key_ordinal, ic.index_column_id
            FROM sys.indexes i
            JOIN sys.index_columns ic ON ic.object_id = i.object_id AND ic.index_id = i.index_id
            JOIN sys.columns c ON c.object_id = ic.object_id AND c.column_id = ic.column_id
            WHERE i.object_id = OBJECT_ID(?) AND i.type IN (1, 2)
            ORDER BY i.index_id, ic.is_included_column, ic.key_ordinal, ic.index_column_id"
           qualified])
         (partition-by :index_name)
         (mapv index-rows->index))))

(defn merge-sqlserver-catalog-info
  "Pure helper merging SQL Server `sys.objects`/`sys.sql_modules` and optional `sys.dm_db_partition_stats` rows onto
  `tables`."
  [tables object-rows stats-rows]
  (let [objs-by-key  (into {}
                           (map (fn [{:keys [schema_name object_name modify_date view_definition]}]
                                  [[schema_name object_name]
                                   (cond-> {}
                                     (not (str/blank? view_definition))
                                     (assoc :view_definition (str/trim view_definition))

                                     (driver.s/->offset-datetime modify_date)
                                     (assoc :table_last_altered_at (driver.s/->offset-datetime modify_date)))]))
                           object-rows)
        stats-by-key (into {}
                           (map (fn [{:keys [schema_name object_name row_count used_bytes]}]
                                  [[schema_name object_name]
                                   (cond-> {}
                                     (some? used_bytes) (assoc :estimated_bytes (long used_bytes))
                                     (some? row_count)  (assoc :estimated_row_count (long row_count)))]))
                           stats-rows)]
    (mapv (fn [{:keys [schema name] :as table}]
            (let [k     [schema name]
                  obj   (get objs-by-key k)
                  stats (get stats-by-key k)]
              (cond-> table
                (:view_definition obj)              (assoc :view_definition (:view_definition obj))
                (:table_last_altered_at obj)        (assoc :table_last_altered_at (:table_last_altered_at obj))
                (some? (:estimated_bytes stats))    (assoc :estimated_bytes (:estimated_bytes stats))
                (and (nil? (:estimated_row_count table))
                     (some? (:estimated_row_count stats)))
                (assoc :estimated_row_count (:estimated_row_count stats)))))
          tables)))

(defmethod sql-jdbc.sync.interface/enrich-active-tables :sqlserver
  [_driver ^Connection conn tables]
  (if (empty? tables)
    tables
    (let [object-rows (try
                        (jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS object_name, o.modify_date,"
                               " m.definition AS view_definition"
                               " FROM sys.objects o"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " LEFT JOIN sys.sql_modules m ON m.object_id = o.object_id"
                               " WHERE o.type IN ('U', 'V')")])
                        (catch Throwable e
                          (log/debugf e "Could not read SQL Server sys.objects / sys.sql_modules metadata")
                          []))
          stats-rows  (try
                        (jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS object_name,"
                               " SUM(CASE WHEN ps.index_id IN (0, 1) THEN ps.row_count ELSE 0 END) AS row_count,"
                               " SUM(ps.used_page_count) * 8192 AS used_bytes"
                               " FROM sys.dm_db_partition_stats ps"
                               " JOIN sys.objects o ON o.object_id = ps.object_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " WHERE o.type IN ('U', 'V')"
                               " GROUP BY s.name, o.name")])
                        (catch Throwable e
                          (log/debugf e "Could not read SQL Server sys.dm_db_partition_stats metadata")
                          []))]
      (merge-sqlserver-catalog-info tables object-rows stats-rows))))

(defmethod driver/describe-table-constraints :sqlserver
  [driver database & {:keys [schema-names table-names] :as options}]
  (let [jdbc-constraints (vec ((get-method driver/describe-table-constraints :sql-jdbc) driver database options))
        schema-allow     (when (some? schema-names) (set schema-names))
        table-allow      (when (some? table-names) (set table-names))
        check-entries    (try
                           (sql-jdbc.execute/do-with-connection-with-options
                            driver database nil
                            (fn [^Connection conn]
                              (->> (jdbc/query
                                    {:connection conn}
                                    [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                                          " cc.name AS constraint_name, cc.definition AS check_clause,"
                                          " cc.is_disabled, c.name AS column_name"
                                          " FROM sys.check_constraints cc"
                                          " JOIN sys.objects o ON o.object_id = cc.parent_object_id"
                                          " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                                          " LEFT JOIN sys.columns c"
                                          "   ON c.object_id = cc.parent_object_id"
                                          "  AND c.column_id = cc.parent_column_id")])
                                   (keep (fn [{:keys [schema_name table_name constraint_name check_clause is_disabled column_name]}]
                                           (when (and (not (str/blank? table_name))
                                                      (not (str/blank? check_clause))
                                                      (or (nil? schema-allow) (contains? schema-allow schema_name))
                                                      (or (nil? table-allow) (contains? table-allow table_name)))
                                             (cond-> {:table-schema    (not-empty schema_name)
                                                      :table-name      table_name
                                                      :constraint-type "check"
                                                      :columns         (if (str/blank? column_name) [] [column_name])
                                                      :check-clause    (str/trim check_clause)
                                                      :is-enforced     (not (bit->bool is_disabled))}
                                               (not (str/blank? constraint_name)) (assoc :name constraint_name)))))
                                   vec)))
                           (catch Throwable e
                             (log/debugf e "Could not read SQL Server sys.check_constraints")
                             []))]
    (into jdbc-constraints check-entries)))

(defmethod driver/llm-sql-dialect-resource :sqlserver [_]
  "metabot/prompts/dialects/sqlserver.md")

(defmethod sql-jdbc.sync/current-user-table-privileges :sqlserver
  [_driver conn-spec & {:keys [timeout-seconds]}]
  ;; role is NULL because HAS_PERMS_BY_NAME checks the current user's effective
  ;; permissions directly rather than querying role-based grants
  (->> (jdbc/query
        conn-spec
        (str/join
         "\n"
         ["SELECT"
          "  NULL AS [role],"
          "  s.name AS [schema],"
          "  o.name AS [table],"
          "  HAS_PERMS_BY_NAME(QUOTENAME(s.name) + '.' + QUOTENAME(o.name), 'OBJECT', 'SELECT') AS [select],"
          "  HAS_PERMS_BY_NAME(QUOTENAME(s.name) + '.' + QUOTENAME(o.name), 'OBJECT', 'UPDATE') AS [update],"
          "  HAS_PERMS_BY_NAME(QUOTENAME(s.name) + '.' + QUOTENAME(o.name), 'OBJECT', 'INSERT') AS [insert],"
          "  HAS_PERMS_BY_NAME(QUOTENAME(s.name) + '.' + QUOTENAME(o.name), 'OBJECT', 'DELETE') AS [delete]"
          "FROM sys.objects o"
          "JOIN sys.schemas s ON o.schema_id = s.schema_id"
          ;; U = user table, V = view
          "WHERE o.type IN ('U', 'V')"])
        (cond-> {} timeout-seconds (assoc :timeout timeout-seconds)))
       (map (fn [row]
              (-> row
                  (update :select pos?)
                  (update :update pos?)
                  (update :insert pos?)
                  (update :delete pos?))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn sqlserver-stats-rows->entries
  "Pure helper combining SQL Server `sys.dm_db_partition_stats`, `sys.default_constraints`, `sys.check_constraints`,
  and `sys.extended_properties` (`MS_Description`) rows into Stage 1B `:tables` and `:columns` entries."
  [partition-rows default-rows check-rows ext-prop-rows]
  (let [tbl-acc (as-> {} acc
                  (reduce (fn [m {:keys [schema_name table_name row_count used_page_count reserved_page_count]}]
                            (if (str/blank? table_name)
                              m
                              (update m [schema_name table_name] merge
                                      (cond-> {}
                                        (some? row_count)           (assoc :row_count (long row_count))
                                        (some? used_page_count)     (assoc :used_page_count (long used_page_count))
                                        (some? reserved_page_count) (assoc :reserved_page_count (long reserved_page_count))))))
                          acc
                          partition-rows)
                  (reduce (fn [m {:keys [schema_name table_name constraint_name definition is_not_trusted]}]
                            (if (or (str/blank? table_name) (not (bit->bool is_not_trusted)))
                              m
                              (update-in m [[schema_name table_name] :untrusted_check_constraints]
                                         (fnil conj [])
                                         (or (not-empty constraint_name) (str/trim (str definition))))))
                          acc
                          check-rows)
                  (reduce (fn [m {:keys [schema_name table_name column_name prop_value]}]
                            (if (or (str/blank? table_name)
                                    (not (str/blank? column_name))
                                    (str/blank? (str prop_value)))
                              m
                              (assoc-in m [[schema_name table_name] :ms_description] (str/trim (str prop_value)))))
                          acc
                          ext-prop-rows))
        col-acc (as-> {} acc
                  (reduce (fn [m {:keys [schema_name table_name column_name definition]}]
                            (if (or (str/blank? table_name)
                                    (str/blank? column_name)
                                    (str/blank? definition))
                              m
                              (assoc-in m [[schema_name table_name column_name] :default-expression]
                                        (str/trim definition))))
                          acc
                          default-rows)
                  (reduce (fn [m {:keys [schema_name table_name column_name definition]}]
                            (if (or (str/blank? table_name)
                                    (str/blank? column_name)
                                    (str/blank? definition))
                              m
                              (update-in m [[schema_name table_name column_name] :check-definitions]
                                         (fnil conj [])
                                         (str/trim definition))))
                          acc
                          check-rows))]
    {:tables  (->> (sort-by first tbl-acc)
                   (keep (fn [[[schema table-name] stats]]
                           (when (seq stats)
                             {:table-schema (not-empty schema)
                              :table-name   table-name
                              :table-stats  stats})))
                   vec)
     :columns (->> (sort-by first col-acc)
                   (keep (fn [[[schema table-name col-name] stats]]
                           (when (seq stats)
                             (merge {:table-schema (not-empty schema)
                                     :table-name   table-name
                                     :column-name  col-name}
                                    stats))))
                   vec)}))

(defmethod driver/describe-column-stats :sqlserver
  [driver database & {:keys [schema-names table-names]}]
  (let [schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))
        allow?       (fn [{:keys [schema_name table_name]}]
                       (and (or (nil? schema-allow) (contains? schema-allow schema_name))
                            (or (nil? table-allow) (contains? table-allow table_name))))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [part-res (driver.s/collect-capability
                       "sys.dm_db_partition_stats"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                               " SUM(CASE WHEN ps.index_id IN (0, 1) THEN ps.row_count ELSE 0 END) AS row_count,"
                               " SUM(ps.used_page_count) AS used_page_count,"
                               " SUM(ps.reserved_page_count) AS reserved_page_count"
                               " FROM sys.dm_db_partition_stats ps"
                               " JOIN sys.objects o ON o.object_id = ps.object_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " WHERE o.type IN ('U', 'V')"
                               " GROUP BY s.name, o.name")]))
             dflt-res (driver.s/collect-capability
                       "sys.default_constraints"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                               " c.name AS column_name, dc.definition"
                               " FROM sys.default_constraints dc"
                               " JOIN sys.objects o ON o.object_id = dc.parent_object_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " JOIN sys.columns c ON c.object_id = dc.parent_object_id"
                               "                   AND c.column_id = dc.parent_column_id")]))
             chk-res  (driver.s/collect-capability
                       "sys.check_constraints"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                               " cc.name AS constraint_name, cc.definition, cc.is_not_trusted,"
                               " c.name AS column_name"
                               " FROM sys.check_constraints cc"
                               " JOIN sys.objects o ON o.object_id = cc.parent_object_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " LEFT JOIN sys.columns c ON c.object_id = cc.parent_object_id"
                               "                        AND c.column_id = cc.parent_column_id")]))
             ext-res  (driver.s/collect-capability
                       "sys.extended_properties"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                               " c.name AS column_name, CAST(ep.value AS NVARCHAR(4000)) AS prop_value"
                               " FROM sys.extended_properties ep"
                               " JOIN sys.objects o ON o.object_id = ep.major_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " LEFT JOIN sys.columns c ON c.object_id = ep.major_id AND c.column_id = ep.minor_id"
                               " WHERE ep.class = 1 AND ep.name = 'MS_Description'")]))
             {:keys [tables columns]} (sqlserver-stats-rows->entries
                                       (filter allow? (:rows part-res))
                                       (filter allow? (:rows dflt-res))
                                       (filter allow? (:rows chk-res))
                                       (filter allow? (:rows ext-res)))]
         {:capabilities {"partition_stats"     (:capability part-res)
                         "default_constraints" (:capability dflt-res)
                         "check_constraints"   (:capability chk-res)
                         "extended_properties" (:capability ext-res)}
          :tables       tables
          :columns      columns})))))

(defn- latest-offset-datetime
  [& vals]
  (reduce (fn [^OffsetDateTime best raw]
            (if-let [dt (driver.s/->offset-datetime raw)]
              (if (or (nil? best) (.isAfter dt best)) dt best)
              best))
          nil
          vals))

(defn sqlserver-index-usage-rows->entries
  "Pure helper converting SQL Server `sys.dm_db_index_usage_stats` rows into Stage 1B usage entries."
  [usage-rows]
  (->> usage-rows
       (keep (fn [{:keys [schema_name table_name read_count last_user_seek last_user_scan last_user_lookup
                          last_user_update]}]
               (when-not (str/blank? table_name)
                 (let [last-q (latest-offset-datetime last_user_seek last_user_scan last_user_lookup)
                       last-u (driver.s/->offset-datetime last_user_update)]
                   {:table-schema (not-empty schema_name)
                    :table-name   table_name
                    :usage        (cond-> {:external_read_count_30d (long (or read_count 0))}
                                    last-q (assoc :last_queried_at last-q)
                                    last-u (assoc :last_updated_at last-u))}))))
       vec))

(defmethod driver/describe-usage-and-lineage :sqlserver
  [driver database & {:keys [schema-names table-names]}]
  (let [schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [ius-res (driver.s/collect-capability
                      "sys.dm_db_index_usage_stats"
                      #(jdbc/query
                        {:connection conn}
                        [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                              " SUM(COALESCE(ius.user_seeks, 0) + COALESCE(ius.user_scans, 0) + COALESCE(ius.user_lookups, 0)) AS read_count,"
                              " MAX(ius.last_user_seek) AS last_user_seek,"
                              " MAX(ius.last_user_scan) AS last_user_scan,"
                              " MAX(ius.last_user_lookup) AS last_user_lookup,"
                              " MAX(ius.last_user_update) AS last_user_update"
                              " FROM sys.dm_db_index_usage_stats ius"
                              " JOIN sys.objects o ON o.object_id = ius.object_id"
                              " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                              " WHERE ius.database_id = DB_ID() AND o.type IN ('U', 'V')"
                              " GROUP BY s.name, o.name")]))
             rows    (filter (fn [{:keys [schema_name table_name]}]
                               (and (or (nil? schema-allow) (contains? schema-allow schema_name))
                                    (or (nil? table-allow) (contains? table-allow table_name))))
                             (:rows ius-res))]
         {:capabilities {"index_usage_stats" (:capability ius-res)}
          :tables       (sqlserver-index-usage-rows->entries rows)})))))

(defn sqlserver-governance-rows->entries
  "Pure helper converting SQL Server `sys.masked_columns` and `sys.security_policies` rows into Stage 1B governance
  `:tables` and `:columns` entries."
  [masked-rows policy-rows]
  {:tables  (->> policy-rows
                 (filter #(not (str/blank? (:table_name %))))
                 (group-by (juxt :schema_name :table_name))
                 (clojure.core/mapv
                  (fn [[[schema table-name] rows]]
                    (let [policies (->> rows (keep :policy_name) (remove str/blank?) distinct sort vec)]
                      {:table-schema (not-empty schema)
                       :table-name   table-name
                       :governance   (cond-> {:has_row_access_policy true}
                                       (seq policies) (assoc :policy_names policies))}))))
   :columns (->> masked-rows
                 (keep (fn [{:keys [schema_name table_name column_name is_masked masking_function]}]
                         (when (and (not (str/blank? table_name))
                                    (not (str/blank? column_name))
                                    (or (nil? is_masked) (bit->bool is_masked)))
                           (let [fn-str (not-empty (some-> masking_function str str/trim))]
                             {:table-schema (not-empty schema_name)
                              :table-name   table_name
                              :column-name  column_name
                              :governance   (cond-> {:is_masked true}
                                              fn-str (assoc :masking_function fn-str
                                                            :policy_name fn-str))}))))
                 vec)})

(defmethod driver/describe-governance :sqlserver
  [driver database & {:keys [schema-names table-names]}]
  (let [schema-allow (when (seq (remove nil? schema-names)) (set (remove nil? schema-names)))
        table-allow  (when (seq (remove nil? table-names)) (set (remove nil? table-names)))
        allow?       (fn [{:keys [schema_name table_name]}]
                       (and (or (nil? schema-allow) (contains? schema-allow schema_name))
                            (or (nil? table-allow) (contains? table-allow table_name))))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [mask-res (driver.s/collect-capability
                       "sys.masked_columns"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT s.name AS schema_name, o.name AS table_name,"
                               " mc.name AS column_name, mc.is_masked, mc.masking_function"
                               " FROM sys.masked_columns mc"
                               " JOIN sys.objects o ON o.object_id = mc.object_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " WHERE mc.is_masked = 1")]))
             pol-res  (driver.s/collect-capability
                       "sys.security_policies"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT DISTINCT s.name AS schema_name, o.name AS table_name,"
                               " pol.name AS policy_name"
                               " FROM sys.security_policies pol"
                               " JOIN sys.security_predicates sp ON sp.object_id = pol.object_id"
                               " JOIN sys.objects o ON o.object_id = sp.target_object_id"
                               " JOIN sys.schemas s ON s.schema_id = o.schema_id"
                               " WHERE pol.is_enabled = 1")]))
             {:keys [tables columns]} (sqlserver-governance-rows->entries
                                       (filter allow? (:rows mask-res))
                                       (filter allow? (:rows pol-res)))]
         {:capabilities {"masked_columns"    (:capability mask-res)
                         "security_policies" (:capability pol-res)}
          :tables       tables
          :columns      columns})))))
