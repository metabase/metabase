(ns metabase.driver.oracle
  (:refer-clojure :exclude [empty? every? mapv not-empty select-keys])
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [honey.sql :as sql]
   [java-time.api :as t]
   [malli.core :as mc]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.common :as sql-jdbc.sync.common]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql.pivot :as sql.pivot]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.boolean-to-comparison :as sql.qp.boolean-to-comparison]
   [metabase.driver.sql.query-processor.empty-string-is-null :as sql.qp.empty-string-is-null]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.performance :refer [empty? every? mapv not-empty select-keys]])
  (:import
   (com.mchange.v2.c3p0 C3P0ProxyConnection)
   (java.security KeyStore)
   (java.sql
    Connection
    DatabaseMetaData
    ResultSet
    SQLException
    Types)
   (java.time
    Instant
    LocalDate
    LocalDateTime
    OffsetDateTime
    ZonedDateTime)
   (oracle.jdbc OracleConnection OracleTypes)
   (oracle.sql TIMESTAMPTZ)))

(set! *warn-on-reflection* true)

;; Turn off Oracle's "centralized configuration providers", which are enabled by default and which read a connect
;; descriptor as instructions rather than as an address: `@config-https://host/path` makes the driver fetch that URL
;; and obey the configuration it returns, and `@config-file:///path` makes it read that file.

;; `(NONE)` is the driver's spelling for "no providers at all". `oracle.jdbc.driver.OracleDriver` reads this in its
;; static initializer, so it has to be set before that class is initialized: the plugin manifest loads this namespace
;; before the `register-jdbc-driver` step that triggers it.
(System/setProperty "oracle.jdbc.configurationProviders" "(NONE)")

(driver/register! :oracle, :parent #{:sql-jdbc ::sql.qp.empty-string-is-null/empty-string-is-null})

(defmethod driver/host-carrying-parameters :oracle
  [_driver]
  ["oracle.net.httpsProxyHost" "oracle.net.socksProxyHost" "oracle.jdbc.ociIamUrl"])

(defmethod driver/non-host-parameters :oracle
  [_driver]
  ["oracle.jdbc.DRCPConnectionPurity" "oracle.jdbc.TcpNoDelay" "oracle.jdbc.azureDatabaseApplicationIdUri"
   "oracle.jdbc.enableErrorUrl" "oracle.jdbc.localhostName" "oracle.jdbc.proxyClientName"
   "oracle.jdbc.readOnlyInstanceAllowed" "oracle.jdbc.redirectUri" "oracle.jdbc.tokenLocation"
   "oracle.net.DOWN_HOSTS_TIMEOUT" "oracle.net.httpsProxyPort" "oracle.net.ldap.security.authentication"
   "oracle.net.ldap.security.credentials" "oracle.net.ldap.security.principal" "oracle.net.ldap.ssl.walletLocation"
   "oracle.net.proxyRemoteDNS" "oracle.net.socksProxyPort" "oracle.net.ssl_server_cert_dn"
   "oracle.net.ssl_server_dn_match" "oracle.net.wallet_location" "server"])

(doseq [[feature supported?] {:convert-timezone                 true
                              :database-routing                 true
                              :datetime-diff                    true
                              :describe-default-expr            true
                              :describe-is-generated            true
                              :describe-is-nullable             true
                              :expression-literals              true
                              :expressions/date                 false
                              :identifiers-with-spaces          true
                              :native-pivot-tables              true
                              :now                              true
                              :percentile-aggregations/discrete true
                              ;; these don't seem to ERROR on Oracle but they don't work as expected either, see
                              ;; https://github.com/metabase/metabase/pull/66982#issuecomment-3667113995
                              :regex/lookaheads-and-lookbehinds false
                              :stage-ctes                       true
                              :table-privileges                 true
                              :table-statistics                 true
                              :metadata/table-row-count-estimates true}]
  (defmethod driver/database-supports? [:oracle feature] [_driver _feature _db] supported?))

(mr/def ::details
  "Oracle database details map."
  [:map
   [:host                          {:optional true} [:maybe string?]]
   [:port                          {:optional true} [:maybe integer?]]
   [:user                          {:optional true} [:maybe string?]]
   [:password                      {:optional true} [:maybe string?]]
   [:sid                           {:optional true} [:maybe string?]]
   [:service-name                  {:optional true} [:maybe string?]]
   [:schema-filters-type           {:optional true} [:enum "inclusion" "exclusion"]]
   [:schema-filters-patterns       {:optional true} [:maybe string?]]
   [:ssl                           {:optional true} [:maybe boolean?]]
   [:ssl-use-keystore              {:optional true} [:maybe boolean?]]
   [:ssl-keystore-value            {:optional true} [:maybe string?]]
   [:ssl-keystore-path             {:optional true} [:maybe string?]]
   [:ssl-keystore-options          {:optional true} [:maybe string?]]
   [:ssl-keystore-password-value   {:optional true} [:maybe string?]]
   [:ssl-use-truststore            {:optional true} [:maybe boolean?]]
   [:ssl-truststore-value          {:optional true} [:maybe string?]]
   [:ssl-truststore-path           {:optional true} [:maybe string?]]
   [:ssl-truststore-options        {:optional true} [:maybe string?]]
   [:ssl-truststore-password-value {:optional true} [:maybe string?]]
   [::mc/default                   :metabase.lib.schema.common/database-details]])

;;; Everything after the `@` in `jdbc:oracle:thin:@...` is a *connect descriptor*, which the driver reads as
;;; instructions and not merely as an address: a scheme there sends it to fetch a URL, read a file, or ask an LDAP
;;; directory where to connect, and the `(KEY=value)` syntax lets a value that escapes its own clause name a different
;;; host entirely. Every detail below is concatenated into that descriptor, so each is allowlisted down to a plain
;;; value first. An allowlist rather than a denylist of the dangerous forms: the punctuation that gives the descriptor
;;; its structure -- `:` `/` `(` `)` `=` `?` `&` `@` `,` -- has no place in a hostname, a port, a SID, or a service
;;; name, and leaving any of it through is what makes `config-https://attacker/x` or `x))(ADDRESS=(HOST=attacker)` a
;;; connection Metabase would open.

(def ^:private host-pattern
  "A hostname or IPv4 literal, or an IPv6 literal in the brackets Oracle needs to tell it from the port separator."
  "(?:[A-Za-z0-9][A-Za-z0-9._-]*|\\[[0-9A-Fa-f:.]+\\])")

(def ^:private detail-patterns
  "What each detail interpolated into the connect descriptor is allowed to look like, keyed by detail."
  {;; one host, or a comma-separated list of hosts that the driver tries in order
   :host         (re-pattern (str host-pattern "(?:\\s*,\\s*" host-pattern ")*"))
   ;; bounded rather than `\d+` so that the `parse-long` in [[validated-details]] is total -- no TCP port needs more
   :port         #"\d{1,5}"
   ;; `$` and `#` are legal in an Oracle identifier; a service name is commonly qualified, e.g.
   ;; `db_high.adb.oraclecloud.com`
   :sid          #"[A-Za-z0-9][A-Za-z0-9._$#-]*"
   :service-name #"[A-Za-z0-9][A-Za-z0-9._$#-]*"})

(def ^:private detail-display-names
  "How the connection form labels each detail, so an error names the field the user can actually see."
  {:host         (deferred-tru "host")
   :port         (deferred-tru "port")
   :sid          (deferred-tru "Oracle system ID (SID)")
   :service-name (deferred-tru "Oracle service name")})

(defn- invalid-detail-exception [detail-key]
  (let [message (tru "Invalid {0}: it must be a plain value, not a URL or an Oracle connect descriptor."
                     (detail-display-names detail-key))]
    (ex-info message {:status-code 400, :message message})))

(defn- validated-details
  "`details` with every value that reaches the connect descriptor reduced to its canonical form: strings trimmed, the
  port read as a number, and blanks dropped so the caller's defaults apply. Throws an `ex-info` when one of them is not
  a plain value of the kind it claims to be. Build the descriptor from the map this returns, so that no value is
  checked in one form and used in another."
  [details]
  (reduce-kv (fn [details detail-key pattern]
               ;; surrounding whitespace is a copy-and-paste artifact rather than an attempt at anything, so it is
               ;; trimmed away instead of being grounds for refusal
               (if-let [value (some-> (detail-key details) str str/trim not-empty)]
                 (do
                   (when-not (re-matches pattern value)
                     (throw (invalid-detail-exception detail-key)))
                   (assoc details detail-key (case detail-key
                                               :port (parse-long value)
                                               :host (str/replace value #"\s*,\s*" ",")
                                               value)))
                 ;; a blank detail names nowhere. Dropping it rather than passing `""` along lets the `:or` defaults in
                 ;; [[sql-jdbc.conn/connection-details->spec]] apply, and keeps a blank port out of [[ssl-spec]]'s `%d`
                 (dissoc details detail-key)))
             details
             detail-patterns))

(defmethod driver/validate-db-details! :oracle
  [_driver details]
  (validated-details details)
  ;; Oracle's connection form has never offered an `additional-options` field, and the one place the driver used to
  ;; honor it -- the SSL branch -- turned it into `?name=value` parameters on the descriptor, which is a way around
  ;; [[connection-property-keys]] below. Warned about here rather than in `connection-details->spec`, which runs for
  ;; every connection pool and every host check; this runs when an admin saves or tests the database.
  (when-not (str/blank? (:additional-options details))
    (log/warn "Ignoring additional-options on an Oracle database: this driver does not support extra JDBC options.")))

(def ^:private connection-property-keys
  "The only detail keys that become JDBC connection properties. Everything else a details map carries -- the SSH tunnel
  keys, the secret bookkeeping, the scheduling options, and anything an API caller invented -- belongs to Metabase, not
  to the Oracle client."
  [:user
   :password
   ;; written by handle-ssl-options, never by a user
   :javax.net.ssl.keyStore
   :javax.net.ssl.keyStorePassword
   :javax.net.ssl.keyStoreType
   :javax.net.ssl.trustStore
   :javax.net.ssl.trustStorePassword
   :javax.net.ssl.trustStoreType
   :oracle.net.authentication_services])

(defmethod driver/prettify-native-form :oracle
  [_ native-form]
  (sql.u/format-sql-and-fix-params :plsql native-form))

(def ^:private database-type->base-type
  (sql-jdbc.sync/pattern-based-database-type->base-type
   [;; Any types -- see http://docs.oracle.com/cd/B28359_01/server.111/b28286/sql_elements001.htm#i107578
    [#"ANYDATA"     :type/*]  ; Instance of a given type with data plus a description of the type (?)
    [#"ANYTYPE"     :type/*]  ; Can be any named SQL type or an unnamed transient type
    [#"ARRAY"       :type/*]
    [#"BFILE"       :type/*]
    [#"BLOB"        :type/*]
    [#"RAW"         :type/*]
    [#"CHAR"        :type/Text]
    [#"CLOB"        :type/OracleCLOB]
    ;; Yes, the DATE is mapped to `:type/DateTime`. Oracle's DATE can store also a time part.
    ;; See the docs - https://docs.oracle.com/en/database/oracle/oracle-database/19/nlspg/datetime-data-types-and-time-zone-support.html#GUID-3A1B7AC6-2EDB-4DDC-9C9D-223D4C72AC74
    [#"DATE"        :type/DateTime]
    [#"DOUBLE"      :type/Float]
    ;; Expression filter type
    [#"^EXPRESSION" :type/*]
    [#"FLOAT"       :type/Float]
    ;; Does this make sense?
    [#"INTERVAL"    :type/DateTime]
    [#"LONG RAW"    :type/*]
    [#"LONG"        :type/Text]
    ;; Media types -- http://docs.oracle.com/cd/B28359_01/server.111/b28286/sql_elements001.htm#i121058
    [#"^ORD"        :type/*]
    [#"NUMBER"      :type/Decimal]
    [#"REAL"        :type/Float]
    [#"REF"         :type/*]
    [#"ROWID"       :type/*]
    ;; Spatial types -- see http://docs.oracle.com/cd/B28359_01/server.111/b28286/sql_elements001.htm#i107588
    [#"^SDO_"       :type/*]
    [#"STRUCT"      :type/*]
    [#"TIMESTAMP(\(\d\))? WITH TIME ZONE"       :type/DateTimeWithTZ]
    [#"TIMESTAMP(\(\d\))? WITH LOCAL TIME ZONE" :type/DateTimeWithLocalTZ]
    [#"TIMESTAMP"   :type/DateTime]
    [#"URI"         :type/Text]
    [#"XML"         :type/*]]))

(defmethod sql-jdbc.sync/database-type->base-type :oracle
  [_ column-type]
  (database-type->base-type column-type))

(mr/def ::spec
  [:map {:closed true}
   [:classname                          :string]
   [:subprotocol                        :string]
   ["v$session.program"                 :string]
   [:user                               {:optional true} [:maybe :string]]
   [:password                           {:optional true} [:maybe :string]]
   [:javax.net.ssl.keyStore             {:optional true} [:maybe (driver-api/instance-of-class java.io.File)]]
   [:javax.net.ssl.keyStorePassword     {:optional true} [:maybe :string]]
   [:javax.net.ssl.keyStoreType         {:optional true} [:maybe :string]]
   [:javax.net.ssl.trustStore           {:optional true} [:maybe (driver-api/instance-of-class java.io.File)]]
   [:javax.net.ssl.trustStorePassword   {:optional true} [:maybe :string]]
   [:javax.net.ssl.trustStoreType       {:optional true} [:maybe :string]]
   [:oracle.net.authentication_services {:optional true} :string]])

;;; both take the values [[validated-details]] returned, which is what makes it safe to concatenate them
(mu/defn- non-ssl-spec :- :map
  [spec         :- ::spec
   host         :- :string
   port         :- :int
   sid          :- [:maybe :string]
   service-name :- [:maybe :string]]
  (assoc spec :subname (str "@" host
                            ":" port
                            (when sid
                              (str ":" sid))
                            (when service-name
                              (str "/" service-name)))))

(mu/defn- ssl-spec :- :map
  [spec         :- ::spec
   host         :- :string
   port         :- :int
   sid          :- [:maybe :string]
   service-name :- [:maybe :string]]
  (assoc spec :subname (format "@(DESCRIPTION=%s(CONNECT_DATA=%s%s))"
                               ;; one address for each host, which the driver tries in order
                               (str/join (for [h (str/split host #",")]
                                           (format "(ADDRESS=(PROTOCOL=tcps)(HOST=%s)(PORT=%d))" h port)))
                               (if sid (str "(SID=" sid ")") "")
                               (if service-name (str "(SERVICE_NAME=" service-name ")") ""))))

(def ^:private ^:const prog-name-property
  "The connection property used by the Oracle JDBC Thin Driver to control the program name."
  "v$session.program")

(defn- guess-keystore-type [^java.io.File keystore-file ^String password]
  (try
    (.getType (KeyStore/getInstance keystore-file (.toCharArray password)))
    (catch Exception _
      ;; Before the introduction of type recognition we always used "JKS",
      ;; so this ensures backwards compatibility.
      "JKS")))

(mu/defn- handle-keystore-options [details :- ::details]
  (let [keystore (driver-api/secret-value-as-file! :oracle details "ssl-keystore")
        password (driver-api/secret-value-as-string :oracle details "ssl-keystore-password")]
    (-> details
        (assoc :javax.net.ssl.keyStoreType (guess-keystore-type keystore password)
               :javax.net.ssl.keyStore keystore
               :javax.net.ssl.keyStorePassword password)
        (dissoc :ssl-use-keystore :ssl-keystore-value :ssl-keystore-path :ssl-keystore-password-value
                :ssl-keystore-created-at :ssl-keystore-password-created-at))))

(mu/defn- handle-truststore-options [details :- ::details]
  (let [truststore (driver-api/secret-value-as-file! :oracle details "ssl-truststore")
        password (driver-api/secret-value-as-string :oracle details "ssl-truststore-password")]
    (-> details
        (assoc :javax.net.ssl.trustStoreType (guess-keystore-type truststore password)
               :javax.net.ssl.trustStore truststore
               :javax.net.ssl.trustStorePassword password)
        (dissoc :ssl-use-truststore :ssl-truststore-value :ssl-truststore-path :ssl-truststore-password-value
                :ssl-truststore-created-at :ssl-truststore-password-created-at))))

(mu/defn- handle-ssl-options [{:keys [password ssl ssl-use-keystore ssl-use-truststore] :as details} :- ::details]
  (if ssl
    (cond-> details
      ssl-use-keystore                       handle-keystore-options
      (and ssl-use-keystore (nil? password)) (assoc :oracle.net.authentication_services "(TCPS)")
      ssl-use-truststore                     handle-truststore-options
      true                                   (dissoc :ssl))
    details))

(mu/defmethod sql-jdbc.conn/connection-details->spec :oracle
  [_driver details :- ::details]
  ;; validated here rather than only in [[driver/validate-db-details!]] so that no connection path -- sync, a query, a
  ;; pool being rebuilt from details saved before this check existed -- can reach the driver without it
  (let [{:keys [host port sid service-name]
         :or   {host "localhost", port 1521}
         :as   details} (validated-details details)
        _         (assert (or sid service-name))
        spec      {:classname "oracle.jdbc.OracleDriver", :subprotocol "oracle:thin"}
        finish-fn (if (:ssl details) ssl-spec non-ssl-spec)
        ;; the v$session.program value has a max length of 48 (see T4Connection), so we have to make it more terse than
        ;; the usual config/mb-version-and-process-identifier string and ensure we truncate to a length of 48
        prog-nm   (as-> (format "MB %s %s" (driver-api/mb-version-info :tag) driver-api/local-process-uuid) s
                    (subs s 0 (min 48 (count s))))]
    ;; an allowlist, not the whole details map: an extra key such as `oracle.net.tns_admin` or
    ;; `oracle.net.httpsProxyHost` would otherwise reach the driver as a connection property and make it read a local
    ;; file, or route its egress through a host of the caller's choosing
    (-> (merge spec (select-keys (handle-ssl-options details) connection-property-keys))
        (assoc prog-name-property prog-nm)
        (finish-fn host port sid service-name))))

(mu/defmethod driver/can-connect? :oracle
  [driver
   details :- ::details]
  (driver/validate-db-details! driver details)
  (sql-jdbc.conn/with-connection-spec-for-testing-connection [jdbc-spec [driver details]]
    (= 1M (first (vals (first (jdbc/query jdbc-spec ["SELECT 1 FROM dual"])))))))

(defmethod driver/db-start-of-week :oracle
  [_driver]
  :sunday)

;;; use Honey SQL 2 `:oracle` `:dialect`
(defmethod sql.qp/quote-style :oracle
  [_driver]
  :oracle)

;;; Oracle mod is a function like mod(x, y) rather than an operator like x mod y
(defn- format-mod
  [_fn [x y]]
  (let [[x-sql & x-args] (sql/format-expr x {:nested true})
        [y-sql & y-args] (sql/format-expr y {:nested true})]
    (into [(format "mod(%s, %s)" x-sql y-sql)]
          cat
          [x-args
           y-args])))

(sql/register-fn! ::mod #'format-mod)

(defn- trunc
  "Truncate a date. See also this [table of format
  templates](http://docs.oracle.com/cd/B28359_01/olap.111/b28126/dml_functions_2071.htm#CJAEFAIA)

      (trunc :day v) -> TRUNC(v, 'day')"
  [format-template v]
  (-> [:trunc v (h2x/literal format-template)]
      ;; trunc() returns a date -- see https://docs.oracle.com/cd/E11882_01/server.112/e10729/ch4datetime.htm#NLSPG253
      (h2x/with-database-type-info "date")))

(defmethod sql.qp/date [:oracle :second-of-minute]
  [_driver _unit v]
  (let [t (h2x/->timestamp v)]
    (h2x/->integer [:floor [::h2x/extract :second t]])))

;; Oracle's `GROUPING()` is single-arg only. `GROUPING_ID(a, b, ...)` is its multi-arg counterpart.
(defmethod sql.pivot/pivot-grouping-hsql :oracle
  [_driver exprs]
  (into [::sql.pivot/grouping-id-fn] exprs))

(defmethod sql.qp/date [:oracle :minute]           [_ _ v] (trunc :mi v))
;; you can only extract minute + hour from TIMESTAMPs, even though DATEs still have them (WTF), so cast first
(defmethod sql.qp/date [:oracle :minute-of-hour]   [_ _ v] [::h2x/extract :minute (h2x/->timestamp v)])
(defmethod sql.qp/date [:oracle :hour]             [_ _ v] (trunc :hh v))
(defmethod sql.qp/date [:oracle :hour-of-day]      [_ _ v] [::h2x/extract :hour (h2x/->timestamp v)])
(defmethod sql.qp/date [:oracle :day]              [_ _ v] (trunc :dd v))
(defmethod sql.qp/date [:oracle :day-of-month]     [_ _ v] [::h2x/extract :day v])
;; [SIC] The format template for truncating to start of week is 'day' in Oracle #WTF
(defmethod sql.qp/date [:oracle :month]            [_ _ v] (trunc :month v))
(defmethod sql.qp/date [:oracle :month-of-year]    [_ _ v] [::h2x/extract :month v])
(defmethod sql.qp/date [:oracle :quarter]          [_ _ v] (trunc :q v))
(defmethod sql.qp/date [:oracle :year]             [_ _ v] (trunc :year v))
(defmethod sql.qp/date [:oracle :year-of-era]      [_ _ v] [::h2x/extract :year v])

(defmethod sql.qp/date [:oracle :week]
  [driver _ v]
  (sql.qp/adjust-start-of-week driver (partial trunc :day) v))

(defmethod sql.qp/date [:oracle :week-of-year-iso]
  [_ _ v]
  ;; the full list of format elements is in https://docs.oracle.com/cd/B19306_01/server.102/b14200/sql_elements004.htm#i34924
  (h2x/->integer [:to_char v (h2x/literal :iw)]))

(defmethod sql.qp/date [:oracle :day-of-year]
  [driver _ v]
  (h2x/inc (h2x/- (sql.qp/date driver :day v) (trunc :year v))))

(defmethod sql.qp/date [:oracle :quarter-of-year]
  [driver _ v]
  (h2x// (h2x/+ (sql.qp/date driver :month-of-year (sql.qp/date driver :quarter v))
                2)
         3))

;; Use locale-independent Julian day arithmetic instead of TO_CHAR(date, 'D') which depends on NLS_TERRITORY (#57794).
;; MOD(TO_NUMBER(TO_CHAR(date, 'J')), 7) gives: Mon=0, Tue=1, Wed=2, Thu=3, Fri=4, Sat=5, Sun=6
;; We add 1 and remap so Sunday=1 to match the AMERICA convention that db-start-of-week :sunday expects.
(defmethod sql.qp/date [:oracle :day-of-week]
  [driver _ v]
  (sql.qp/adjust-day-of-week
   driver
   (h2x/+ [::mod (h2x/+ [:to_number [:to_char v (h2x/literal :J)]] [:inline 1]) [:inline 7]] [:inline 1])
   (driver.common/start-of-week-offset driver)
   (fn mod-fn [& args]
     (into [::mod] args))))

(defmethod sql.qp/current-datetime-honeysql-form :oracle
  [_]
  (h2x/with-database-type-info [:raw "CURRENT_TIMESTAMP"] "timestamp with time zone"))

(defmethod sql.qp/->honeysql [:oracle :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [expr          (sql.qp/->honeysql driver arg)
        has-timezone? (or (sql.qp.u/field-with-tz? arg)
                          (h2x/is-of-type? expr #"timestamp(\(\d\))? with time zone"))
        _             (sql.u/validate-convert-timezone-args has-timezone? target-timezone source-timezone)
        ;; `FROM_TZ` only accepts a `TIMESTAMP`; Oracle refuses to implicitly promote a `DATE` (ORA-00932), so cast
        ;; dates to a plain `TIMESTAMP` first (#27186).
        expr          (cond-> expr
                        (or (instance? LocalDate expr)
                            (h2x/is-of-type? expr "date"))
                        h2x/->timestamp)]
    (-> (if has-timezone?
          expr
          [:from_tz expr (sql.qp/->honeysql driver (or source-timezone (driver-api/results-timezone-id)))])
        (h2x/at-time-zone target-timezone)
        h2x/->timestamp)))

(defmethod sql.qp/integer-dbtype :oracle
  [_]
  "NUMBER(19)")

(def ^:private legacy-max-identifier-length
  "Maximal identifier length for Oracle < 12.2"
  30)

(defmethod driver/escape-alias :oracle
  [_driver s]
  ;; Oracle identifiers are not allowed to contain double quote marks or the NULL character; just strip them out.
  ;; (https://docs.oracle.com/cd/B19306_01/server.102/b14200/sql_elements008.htm)
  (let [s (str/replace s #"[\"\u0000]" "_")]
    (driver.impl/truncate-alias s legacy-max-identifier-length)))

(defmethod sql.qp/->honeysql [:oracle :substring]
  [driver [_ _opts arg start length]]
  (if length
    [:substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver start) (sql.qp/->honeysql driver length)]
    [:substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver start)]))

(defmethod sql.qp/->honeysql [:oracle :concat]
  [driver [_ _opts & args]]
  (transduce
   (map (partial sql.qp/->honeysql driver))
   (completing
    (fn [x y]
      (if x
        [:concat x y]
        y)))
   ;; concat will always have at least two args
   nil
   args))

(defmethod sql.qp/->honeysql [:oracle :regex-match-first]
  [driver [_ _opts arg pattern]]
  [:regexp_substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver pattern)])

(defn- num-to-ds-interval [unit v]
  (let [v (if (number? v)
            [:inline v]
            v)]
    [:numtodsinterval v (h2x/literal unit)]))

(defn- num-to-ym-interval [unit v]
  (let [v (if (number? v)
            [:inline v]
            v)]
    [:numtoyminterval v (h2x/literal unit)]))

(def ^:private timestamp-types
  #{"timestamp" "timestamp with time zone" "timestamp with local time zone"})

(defn- cast-to-timestamp-if-needed
  "If `hsql-form` isn't already one of the [[timestamp-types]], cast it to `timestamp`."
  [hsql-form]
  (h2x/cast-unless-type-in "timestamp" timestamp-types hsql-form))

(defn- cast-to-date-if-needed
  "If `hsql-form` isn't already one of the [[timestamp-types]] *or* `date`, cast it to `date`."
  [hsql-form]
  (h2x/cast-unless-type-in "date" (conj timestamp-types "date") hsql-form))

(defn- add-months [hsql-form amount]
  ;; `add_months()` returns a `date`, which has no time zone. Convert a timestamp with time zone to the results
  ;; timezone first, so the months are added in that timezone.
  (let [hsql-form (cond-> hsql-form
                    (h2x/is-of-type? hsql-form #"(?i)timestamp(\(\d\))? with time zone")
                    (h2x/at-time-zone (driver-api/results-timezone-id)))]
    (-> [:add_months (cast-to-date-if-needed hsql-form) amount]
        (h2x/with-database-type-info "date"))))

(defmethod sql.qp/add-interval-honeysql-form :oracle
  [driver hsql-form amount unit]
  ;; use add_months() for months since Oracle will barf if you try to do something like 2022-03-31 + 3 months since
  ;; June 31st doesn't exist. add_months() can figure it out tho.
  (case unit
    :quarter (recur driver hsql-form (* 3 amount) :month)
    :month   (add-months hsql-form amount)
    :second  (h2x/+ (cast-to-timestamp-if-needed hsql-form) (num-to-ds-interval :second amount))
    :minute  (h2x/+ (cast-to-timestamp-if-needed hsql-form) (num-to-ds-interval :minute amount))
    :hour    (h2x/+ (cast-to-timestamp-if-needed hsql-form) (num-to-ds-interval :hour   amount))
    :day     (h2x/+ (cast-to-date-if-needed hsql-form)      (num-to-ds-interval :day    amount))
    :week    (h2x/+ (cast-to-date-if-needed hsql-form)      (num-to-ds-interval :day    (h2x/* amount [:inline 7])))
    :year    (h2x/+ (cast-to-date-if-needed hsql-form)      (num-to-ym-interval :year   amount))))

(defmethod sql.qp/unix-timestamp->honeysql [:oracle :seconds]
  [_driver _unit field-or-value]
  (h2x/+ [:raw "timestamp '1970-01-01 00:00:00 UTC'"]
         (num-to-ds-interval :second field-or-value)))

(defmethod sql.qp/float-dbtype :oracle
  [_]
  :BINARY_DOUBLE)

(defmethod sql.qp/->date :oracle
  [_ value]
  (trunc :dd value))

(defmethod sql.qp/cast-temporal-string [:oracle :Coercion/ISO8601->DateTime]
  [_driver _coercion-strategy expr]
  [:to_timestamp [:replace expr "T" " "] "YYYY-MM-DD HH24:MI:SS"])

(defmethod sql.qp/cast-temporal-string [:oracle :Coercion/ISO8601->Date]
  [_driver _coercion-strategy expr]
  [:to_date expr "YYYY-MM-DD"])

(defmethod sql.qp/cast-temporal-string [:oracle :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  [:to_timestamp expr "YYYYMMDDHH24miSS"])

(defmethod sql.qp/cast-temporal-byte [:oracle :Coercion/YYYYMMDDHHMMSSBytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/YYYYMMDDHHMMSSString->Temporal
                               [:utl_raw.cast_to_varchar2 expr]))

(defmethod sql.qp/cast-temporal-byte [:oracle :Coercion/ISO8601Bytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/ISO8601->DateTime
                               [:utl_raw.cast_to_varchar2 expr]))

(defmethod sql.qp/unix-timestamp->honeysql [:oracle :milliseconds]
  [driver _ field-or-value]
  (sql.qp/unix-timestamp->honeysql driver :seconds (h2x// field-or-value [:inline 1000])))

(defmethod sql.qp/unix-timestamp->honeysql [:oracle :microseconds]
  [driver _ field-or-value]
  (sql.qp/unix-timestamp->honeysql driver :seconds (h2x// field-or-value [:inline 1000000])))

(defn- time-zoned-trunc
  "Same as [[trunc]], but truncates `x` to `unit` in the results timezone
   if `x` is a timestamp with time zone."
  [unit x]
  (let [x (cond-> x
            (h2x/is-of-type? x #"(?i)timestamp(\(\d\))? with time zone")
            (h2x/at-time-zone (driver-api/results-timezone-id)))]
    (trunc unit x)))

(defmethod sql.qp/datetime-diff [:oracle :year]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 12))

(defmethod sql.qp/datetime-diff [:oracle :quarter]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 3))

(defmethod sql.qp/datetime-diff [:oracle :month]
  [_driver _unit x y]
  [:MONTHS_BETWEEN (time-zoned-trunc :dd y) (time-zoned-trunc :dd x)])

(defmethod sql.qp/datetime-diff [:oracle :week]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :day x y) 7))

(defmethod sql.qp/datetime-diff [:oracle :day]
  [_driver _unit x y]
  (h2x/- (time-zoned-trunc :dd y) (time-zoned-trunc :dd x)))

(defn- utc-days-diff
  "Calculates the number of fractional days between `x` and `y`, converting to UTC if the
   args are timestamps with time zones. This is needed because some time zones don't have
   24 hours in every day, which can cause incorrect results if we calculate the number of
   hours, minutes, or seconds between two timestamps with naive subtraction."
  [x y]
  (let [x (cond-> x
            (h2x/is-of-type? x #"(?i)timestamp(\(\d\))? with time zone")
            (h2x/at-time-zone "UTC"))
        y (cond-> y
            (h2x/is-of-type? y #"(?i)timestamp(\(\d\))? with time zone")
            (h2x/at-time-zone "UTC"))]
    (h2x/- (h2x/->date y) (h2x/->date x))))

(defmethod sql.qp/datetime-diff [:oracle :hour] [_driver _unit x y] (h2x/* (utc-days-diff x y) 24))
(defmethod sql.qp/datetime-diff [:oracle :minute] [_driver _unit x y] (h2x/* (utc-days-diff x y) 1440))
(defmethod sql.qp/datetime-diff [:oracle :second] [_driver _unit x y] (h2x/* (utc-days-diff x y) 86400))

;; Oracle doesn't support `LIMIT n` syntax. Instead we have to use `WHERE ROWNUM <= n` (`NEXT n ROWS ONLY` isn't
;; supported on Oracle versions older than 12). This has to wrap the actual query, e.g.
;;
;; SELECT *
;; FROM (
;;     SELECT *
;;     FROM employees
;;     ORDER BY employee_id
;; )
;; WHERE ROWNUM < 10;
;;
;; This wrapping can cause problems if there is an ambiguous column reference in the nested query (i.e. two columns
;; with the same alias name). To ensure that doesn't happen, those column references need to be disambiguated first
;;
;; To do an offset we have to do something like:
;;
;; SELECT *
;; FROM (
;;     SELECT __table__.*, ROWNUM AS __rownum__
;;     FROM (
;;         SELECT *
;;         FROM employees
;;         ORDER BY employee_id
;;     ) __table__
;;     WHERE ROWNUM <= 150
;; )
;; WHERE __rownum__ >= 100;
;;
;; See metabase#3568 and the Oracle documentation for more details:
;; http://docs.oracle.com/cd/B19306_01/server.102/b14200/pseudocolumns009.htm
(defmethod sql.qp/apply-top-level-clause [:oracle :limit]
  [_ _ honeysql-query {value :limit}]
  {:pre [(number? value)]}
  {:select [:*]
   ;; if `honeysql-query` doesn't have a `SELECT` clause yet (which might be the case when using a source query) fall
   ;; back to including a `SELECT *` just to make sure a valid query is produced
   :from   [(-> (merge {:select [:*]}
                       honeysql-query)
                (update :select sql.u/select-clause-deduplicate-aliases))]
   :where  [:<= [:raw "rownum"] [:inline value]]})

(defmethod sql.qp/apply-top-level-clause [:oracle :page]
  [driver _ honeysql-query {{:keys [items page]} :page}]
  {:pre [(number? items) (number? page)]}
  (let [offset (* (dec page) items)]
    (if (zero? offset)
      ;; if there's no offset we can use use the single-nesting implementation for `apply-limit`
      (sql.qp/apply-top-level-clause driver :limit honeysql-query {:limit items})
      ;; if we need to do an offset we have to do double-nesting
      {:select [:*]
       :from   [{:select [:__table__.* [[:raw "rownum"] :__rownum__]]
                 :from   [[(merge {:select [:*]}
                                  honeysql-query)
                           :__table__]]
                 :where  [:<= [:raw "rownum"] [:inline (+ offset items)]]}]
       :where  [:> :__rownum__ offset]})))

;; Prior to version 23, Oracle does not have a separate boolean type and instead uses 0/1 which are mapped to
;; :database-type "NUMBER" and :base-type :type/Decimal.
(def ^:private boolean-field-types #{:type/Boolean :type/Decimal})

;; Oracle 23+ supports booleans in conditional expressions. Once Oracle 21c and 19c are no longer supported, we can
;; drop these boolean->comparison conversions.
(defn- boolean->comparison [clause]
  (sql.qp.boolean-to-comparison/boolean->comparison clause boolean-field-types))

(defmethod sql.qp/apply-top-level-clause [:oracle :filter]
  [driver _ honeysql-form query]
  (->> (update query :filter boolean->comparison)
       ((get-method sql.qp/apply-top-level-clause [:sql :filter]) driver :filter honeysql-form)))

(defmethod sql.qp/apply-top-level-clause [:oracle :filters]
  [driver _ honeysql-form query]
  (->> (update query :filters #(mapv boolean->comparison %))
       ((get-method sql.qp/apply-top-level-clause [:sql :filters]) driver :filters honeysql-form)))

;; Oracle doesn't support `TRUE`/`FALSE`; use `1`/`0`, respectively; convert these booleans to numbers.
(defmethod sql.qp/->honeysql [:oracle Boolean]
  [_ bool]
  [:inline (if bool 1 0)])

(defmethod sql.qp/->honeysql [:oracle :and]
  [driver clause]
  (->> (mapv boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :and]) driver)))

(defmethod sql.qp/->honeysql [:oracle :or]
  [driver clause]
  (->> (mapv boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :or]) driver)))

(defmethod sql.qp/->honeysql [:oracle :not]
  [driver clause]
  (->> (mapv boolean->comparison clause)
       ((get-method sql.qp/->honeysql [:sql :not]) driver)))

(defmethod sql.qp/->honeysql [:oracle :case]
  [driver clause]
  (->> (sql.qp.boolean-to-comparison/case-boolean->comparison clause boolean-field-types)
       ((get-method sql.qp/->honeysql [:sql :case]) driver)))

(defmethod sql.qp/->honeysql [:oracle ::sql.qp/cast-to-text]
  [driver [_ _opts expr]]
  (sql.qp/->honeysql driver [::sql.qp/cast {} expr "varchar2(256)"]))

(defmethod driver/humanize-connection-error-message :oracle
  [_ messages]
  ;; if the connection error message is caused by the assertion above checking whether sid or service-name is set,
  ;; return a slightly nicer looking version. Otherwise just return message as-is
  (let [message (first messages)]
    (if (str/includes? message "(or sid service-name)")
      "You must specify the SID and/or the Service Name."
      message)))

(defn- remove-rownum-column
  "Remove the `:__rownum__` column from results, if present."
  [respond {:keys [cols], :as metadata} rows]
  (if-not (contains? (set (map :name cols)) "__rownum__")
    (respond metadata rows)
    ;; if we added __rownum__ it will always be the last column and value so we can just remove that
    (respond (update metadata :cols butlast)
             (eduction
              (fn [rf]
                (fn
                  ([]        (rf))
                  ([acc]     (rf acc))
                  ([acc row] (rf acc (butlast row)))))
              rows))))

(defmethod driver/execute-reducible-query :oracle
  [driver query context respond]
  ((get-method driver/execute-reducible-query :sql-jdbc) driver query context (partial remove-rownum-column respond)))

(defmethod driver/db-default-timezone :oracle
  [driver database]
  (sql-jdbc.execute/do-with-connection-with-options
   driver database nil
   (fn [^Connection conn]
     (with-open [stmt (.prepareStatement conn "SELECT DBTIMEZONE FROM dual")
                 rset (.executeQuery stmt)]
       (when (.next rset)
         (.getString rset 1))))))

(defmethod sql-jdbc.sync/excluded-schemas :oracle
  [_]
  #{"ANONYMOUS"
    ;; TODO - are there other APEX tables we want to skip? Maybe we should make this a pattern instead? (#"^APEX_")
    "APEX_040200"
    "APPQOSSYS"
    "AUDSYS"
    "CTXSYS"
    "DBSNMP"
    "DIP"
    "DVSYS"
    "GSMADMIN_INTERNAL"
    "GSMCATUSER"
    "GSMUSER"
    "LBACSYS"
    "MDSYS"
    "OLAPSYS"
    "ORDDATA"
    "ORDSYS"
    "OUTLN"
    "RDSADMIN"
    "SYS"
    "SYSBACKUP"
    "SYSDG"
    "SYSKM"
    "SYSTEM"
    "WMSYS"
    "XDB"
    "XS$NULL"})

(defn- query-row-count-estimates
  "The row count estimates of the tables that the user of `conn` can see, by schema and table name, without the
  temporary tables and the tables of the excluded system schemas."
  [driver ^Connection conn]
  (let [excluded (vec (sql-jdbc.sync/excluded-schemas driver))]
    (sql-jdbc.sync/row-count-estimates
     (juxt :owner :table_name) :num_rows
     ;; Oracle fills `NUM_ROWS` only when it collects statistics on the table, and `ALL_TABLES` has no views. The
     ;; statistics of a temporary table can count rows that this session never sees. Leaving out the excluded schemas
     ;; keeps the result small.
     (jdbc/query {:connection conn}
                 (into [(str "SELECT owner, table_name, num_rows FROM all_tables"
                             " WHERE num_rows > 0 AND temporary = 'N'"
                             " AND owner NOT IN (" (str/join ", " (repeat (count excluded) "?")) ")")]
                       excluded)
                 {:timeout sql-jdbc.sync/row-count-estimates-timeout-seconds}))))

(defmethod sql-jdbc.sync/active-tables :oracle
  [driver ^Connection conn & args]
  (sql-jdbc.sync/with-row-count-estimates driver (str "user " (.getUserName (.getMetaData conn)))
    #(query-row-count-estimates driver conn) (juxt :schema :name)
    (apply (get-method sql-jdbc.sync/active-tables :sql-jdbc) driver conn args)))

;;; ------------------------------------------------ Table statistics -----------------------------------------------

(mu/defn- real-time-statistics? :- :boolean
  "Whether the `ALL_TAB_STATISTICS` of `database` has the column `NOTES`, which came with real-time statistics in
  Oracle 19c. True when the version is not known."
  [database :- :map]
  (if-let [version (-> database :dbms-version :semantic-version)]
    (boolean (driver.u/semantic-version-gte version [19]))
    true))

(mu/defn- statistics-rows :- [:sequential :map]
  "The optimizer statistics of the columns of `table`, each with the table's row count and sample size, with
  kebab-case keys. None when the table's statistics are stale or not global, and none for a column whose statistics
  are older than the table's row count. Oracle marks statistics stale when the inserts, updates and deletes since the
  gather are more than the table preference `STALE_PERCENT` of the rows (10% by default)."
  [database :- :map
   table    :- :map]
  (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec database)
              [(str "SELECT c.column_name, c.num_distinct, c.num_nulls, c.sample_size AS column_sample_size,"
                    " t.num_rows, t.sample_size"
                    " FROM all_tab_col_statistics c"
                    " JOIN all_tab_statistics t ON t.owner = c.owner AND t.table_name = c.table_name"
                    " AND t.partition_name IS NULL AND t.object_type = 'TABLE'"
                    " WHERE c.owner = ? AND c.table_name = ? AND t.stale_stats = 'NO' AND t.num_rows IS NOT NULL"
                    " AND t.global_stats = 'YES'"
                    ;; a gather of some columns writes a new row count and keeps the old statistics of the others
                    " AND c.last_analyzed >= t.last_analyzed"
                    ;; real-time statistics add a second row for the table and each column, of the changes since
                    ;; the gather
                    (when (real-time-statistics? database)
                      " AND (t.notes IS NULL OR t.notes NOT LIKE '%STATS_ON_CONVENTIONAL_DML%')")
                    " AND (c.notes IS NULL OR c.notes NOT LIKE '%STATS_ON_CONVENTIONAL_DML%')")
               (:schema table) (:name table)]
              {:timeout     sql-jdbc.sync/table-statistics-timeout-seconds
               :identifiers u/->kebab-case-en}))

(mu/defn- ->long :- [:maybe :int]
  "`n` as a long, or nil when it is nil or outside the range of a long."
  [n :- [:maybe number?]]
  (when (and n (<= Long/MIN_VALUE n Long/MAX_VALUE))
    (long n)))

(mu/defn- sampled? :- :boolean
  "Whether the gather of the statistics in `row` read a sample of the table's rows, not all of them."
  [{:keys [num-rows sample-size]} :- :map]
  (let [sample-size (->long sample-size)
        rows        (->long num-rows)]
    (boolean (and sample-size rows (< sample-size rows)))))

(mu/defn- column-fingerprint :- [:maybe ::driver/table-statistics.fingerprint]
  "The partial fingerprint of a column from its statistics in `row`. `NUM_DISTINCT` does not count NULL and a
  fingerprint does, so a column with NULLs gets `NUM_DISTINCT` + 1. A `NUM_DISTINCT` of 0 gives no distinct count.
  Nil when a number is outside the range of a long, when the numbers do not fit the row count, or, after a gather of
  all the rows, when the column's values and NULLs do not add up to the row count, as for a column whose statistics
  are older than the row count but have the same `LAST_ANALYZED`."
  [{:keys [num-distinct num-nulls num-rows column-sample-size] :as row} :- :map]
  (let [numbers [num-distinct num-nulls num-rows column-sample-size]]
    (when (every? #(or (nil? %) (->long %)) numbers)
      (let [[distinct-count nulls rows values] (map ->long numbers)]
        (when (and nulls
                   rows
                   (<= nulls rows)
                   (<= (or distinct-count 0) (- rows nulls))
                   (or (sampled? row)
                       (= rows (+ nulls (or values 0)))))
          {:global (cond-> {}
                     (pos? rows)
                     (assoc :nil% (/ (double nulls) rows))

                     (some-> distinct-count pos?)
                     (assoc :distinct-count (+ distinct-count (if (pos? nulls) 1 0))))})))))

(mu/defmethod driver/table-statistics :oracle :- ::driver/table-statistics.result
  [_driver database table fields {:keys [want]}]
  (let [want?     #(or (empty? want) (contains? want %))
        rows      (when (or (want? :fingerprint) (want? :row-count))
                    (statistics-rows database table))
        ;; `LAST_ANALYZED` is a `DATE` in the time of the database server, with no time zone, so the origin has no
        ;; `:collected-at`. A gather of all the rows, as with the default sample size, estimates the distinct count.
        origin    {:source :catalog :kind (if (some-> (first rows) sampled?) :sampled :estimate)}
        by-name   (u/index-by :column-name rows)
        by-field  (when (want? :fingerprint)
                    (into {}
                          (keep (fn [{:keys [id] field-name :name}]
                                  (when-let [fingerprint (some-> (by-name field-name) column-fingerprint)]
                                    (when (seq (:global fingerprint))
                                      [id {:fingerprint fingerprint :origin origin}]))))
                          fields))
        row-count (some-> (first rows) :num-rows ->long)]
    (cond-> {}
      (and row-count (want? :row-count)) (assoc :row-count {:value row-count :origin origin})
      (seq by-field)                     (assoc :fields by-field))))

(defmethod driver/escape-entity-name-for-metadata :oracle
  [_ entity-name]
  (str/replace entity-name "/" "//"))

(defmethod sql-jdbc.describe-table/get-table-pks :oracle
  [_driver ^Connection conn _db-name-or-nil table]
  (let [^DatabaseMetaData metadata (.getMetaData conn)]
    (into [] (sql-jdbc.sync.common/reducible-results
              #(.getPrimaryKeys metadata nil nil (:name table))
              (fn [^ResultSet rs] #(.getString rs "COLUMN_NAME"))))))

(defmethod sql-jdbc.execute/set-timezone-sql :oracle
  [_]
  "ALTER session SET time_zone = %s")

;; Oracle doesn't support `CLOSE_CURSORS_AT_COMMIT`. Otherwise this method is basically the same as the default impl
(defmethod sql-jdbc.execute/prepared-statement :oracle
  [driver ^Connection conn ^String sql params]
  (let [stmt (.prepareStatement conn sql
                                ResultSet/TYPE_FORWARD_ONLY
                                ResultSet/CONCUR_READ_ONLY)]
    (try
      (try
        (.setFetchDirection stmt ResultSet/FETCH_FORWARD)
        (catch Throwable e
          (log/debugf "Error setting result set fetch direction to FETCH_FORWARD: %s" (ex-message e))))
      (sql-jdbc.execute/set-parameters! driver stmt params)
      stmt
      (catch Throwable e
        (.close stmt)
        (throw e)))))

;; similar rationale to prepared-statement above
(defmethod sql-jdbc.execute/statement :oracle
  [_driver ^Connection conn]
  (let [stmt (.createStatement conn
                               ResultSet/TYPE_FORWARD_ONLY
                               ResultSet/CONCUR_READ_ONLY)]
    (try
      (try
        (.setFetchDirection stmt ResultSet/FETCH_FORWARD)
        (catch Throwable e
          (log/debugf "Error setting result set fetch direction to FETCH_FORWARD: %s" (ex-message e))))
      stmt
      (catch Throwable e
        (.close stmt)
        (throw e)))))

;; instead of returning a CLOB object, return the String. (#9026)
(defmethod sql-jdbc.execute/read-column-thunk [:oracle Types/CLOB]
  [_driver ^ResultSet rs _rsmeta ^Integer i]
  (fn []
    (.getString rs i)))

(defmethod sql-jdbc.execute/read-column-thunk [:oracle OracleTypes/TIMESTAMPTZ]
  [_driver ^ResultSet rs _rsmeta ^Integer i]
  ;; Oracle `TIMESTAMPTZ` types can have either a zone offset *or* a zone ID; you could fetch either `OffsetDateTime`
  ;; or `ZonedDateTime` using `.getObject`, but fetching the wrong type will result in an Exception, meaning we have
  ;; try both and wrap the first in a try-catch. As far as I know there's now way to tell whether the value has a zone
  ;; offset or ID without first fetching a `TIMESTAMPTZ` object. So to avoid the try-catch we can fetch the
  ;; `TIMESTAMPTZ` and use `.offsetDateTimeValue` instead.
  (fn []
    (when-let [^TIMESTAMPTZ t (.getObject rs i TIMESTAMPTZ)]
      (let [^C3P0ProxyConnection proxy-conn (.. rs getStatement getConnection)
            conn                            (.unwrap proxy-conn OracleConnection)]
        (.offsetDateTimeValue t conn)))))

(defmethod sql-jdbc.execute/read-column-thunk [:oracle OracleTypes/TIMESTAMPLTZ]
  [_driver ^ResultSet rs _rsmeta ^Integer i]
  ;; `.offsetDateTimeValue` with TIMESTAMPLTZ returns the incorrect value with daylight savings time, so instead of
  ;; trusting Oracle to get time zones right we assume the string value from `.getNString` is correct and is in a format
  ;; we can parse.
  (fn []
    (u.date/parse (.getNString rs i))))

(defmethod sql.qp/inline-value [:oracle OffsetDateTime]
  [_ t]
  ;; Oracle doesn't like `Z` to mean UTC
  (format "timestamp '%s'" (-> (t/format "yyyy-MM-dd HH:mm:ss.SSS ZZZZZ" t)
                               (str/replace #" Z$" " UTC"))))

(defmethod sql.qp/inline-value [:oracle ZonedDateTime]
  [_ t]
  (format "timestamp '%s'" (-> (t/format "yyyy-MM-dd HH:mm:ss.SSS VV" t)
                               (str/replace #" Z$" " UTC"))))

(defmethod sql.qp/inline-value [:oracle Instant]
  [driver t]
  (sql.qp/inline-value driver (t/zoned-date-time t (t/zone-id "UTC"))))

(defmethod sql.qp/inline-value [:oracle LocalDateTime]
  [_driver dt]
  (if (zero? (:milli-of-second (t/as-map dt)))
    ;; Use `to_date` instead of `date '1970-01-01 00:00:00'` cast because
    ;; the latter depends on Oracle's NLS_DATE_FORMAT and will error on most installs
    (format "to_date('%s', 'YYYY-MM-DD HH24:MI:SS')" (u.date/format "yyyy-MM-dd HH:mm:ss" dt))
    (format "timestamp '%s'" (u.date/format "yyyy-MM-dd HH:mm:ss.SSS" dt))))

;; Oracle doesn't really support boolean types so use bits instead (See #11592, similar issue for SQL Server)
(defmethod driver.sql/->prepared-substitution [:oracle Boolean]
  [driver bool]
  (driver.sql/->prepared-substitution driver (if bool 1 0)))

(defmethod sql-jdbc/impl-query-canceled? :oracle [_ ^SQLException e]
  (= (.getErrorCode e) 1013))

(defmethod sql-jdbc/impl-table-known-to-not-exist? :oracle
  [_ ^SQLException e]
  (= (.getErrorCode e) 942))

(defmethod driver/llm-sql-dialect-resource :oracle [_]
  "metabot/prompts/dialects/oracle.md")

(defmethod sql-jdbc.sync/current-user-table-privileges :oracle
  [_driver conn-spec & {:keys [timeout-seconds]}]
  ;; ALL_TABLES/ALL_VIEWS are user-scoped views that only show objects accessible to the current user.
  ;; Write privileges come from three sources: ownership, ALL_TAB_PRIVS (includes role/PUBLIC grants),
  ;; and system privileges (e.g. INSERT ANY TABLE) via SESSION_PRIVS.
  (->> (jdbc/query
        conn-spec
        (str/join
         "\n"
         ["WITH accessible_objects AS ("
          "  SELECT owner, table_name FROM all_tables"
          "  UNION ALL"
          "  SELECT owner, view_name AS table_name FROM all_views"
          "),"
          "sys_privs AS ("
          "  SELECT privilege FROM session_privs"
          "  WHERE privilege IN ('INSERT ANY TABLE', 'UPDATE ANY TABLE', 'DELETE ANY TABLE')"
          ")"
          "SELECT"
          "  NULL AS \"role\","
          "  ao.owner AS \"schema\","
          "  ao.table_name AS \"table\","
          "  1 AS \"select\","
          "  CASE WHEN ao.owner = SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA')"
          "       OR EXISTS (SELECT 1 FROM sys_privs WHERE privilege = 'INSERT ANY TABLE')"
          "       OR EXISTS (SELECT 1 FROM all_tab_privs p"
          "                  WHERE p.table_schema = ao.owner AND p.table_name = ao.table_name"
          "                    AND p.privilege = 'INSERT')"
          "       THEN 1 ELSE 0 END AS \"insert\","
          "  CASE WHEN ao.owner = SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA')"
          "       OR EXISTS (SELECT 1 FROM sys_privs WHERE privilege = 'UPDATE ANY TABLE')"
          "       OR EXISTS (SELECT 1 FROM all_tab_privs p"
          "                  WHERE p.table_schema = ao.owner AND p.table_name = ao.table_name"
          "                    AND p.privilege = 'UPDATE')"
          "       THEN 1 ELSE 0 END AS \"update\","
          "  CASE WHEN ao.owner = SYS_CONTEXT('USERENV', 'CURRENT_SCHEMA')"
          "       OR EXISTS (SELECT 1 FROM sys_privs WHERE privilege = 'DELETE ANY TABLE')"
          "       OR EXISTS (SELECT 1 FROM all_tab_privs p"
          "                  WHERE p.table_schema = ao.owner AND p.table_name = ao.table_name"
          "                    AND p.privilege = 'DELETE')"
          "       THEN 1 ELSE 0 END AS \"delete\""
          "FROM accessible_objects ao"])
        (cond-> {} timeout-seconds (assoc :timeout timeout-seconds)))
       ;; Oracle SQL has no BOOLEAN type before 23c, so CASE returns 1/0
       (map (fn [row]
              (-> row
                  (update :select pos?)
                  (update :update pos?)
                  (update :insert pos?)
                  (update :delete pos?))))))

(defmethod sql.qp/transform-literal-like-pattern-honeysql :oracle
  [_driver like-rhs-honeysql]
  [:escape like-rhs-honeysql [:raw "CHR(92)"]])
