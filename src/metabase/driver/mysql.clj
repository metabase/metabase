(ns metabase.driver.mysql
  "MySQL driver. Builds off of the SQL-JDBC driver."
  (:refer-clojure :exclude [get-in mapv some not-empty])
  (:require
   [buddy.core.codecs :as codecs]
   [clojure.java.io :as jio]
   [clojure.java.jdbc :as jdbc]
   [clojure.set :as set]
   [clojure.string :as str]
   [honey.sql :as sql]
   [java-time.api :as t]
   [malli.util :as mut]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.mysql.actions :as mysql.actions]
   [metabase.driver.mysql.ddl :as mysql.ddl]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.common :as sql-jdbc.common]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.quoting :as quoting :refer [quote-columns]]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.interface :as sql-jdbc.sync.interface]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.query-processor.like-escape-char-built-in :as like-escape-char-built-in]
   [metabase.driver.sql.query-processor.util :as sql.qp.u]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.sync :as driver.s]
   [metabase.driver.util :as driver.u]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [deferred-tru tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.match :as match]
   [metabase.util.memoize :as memoize]
   [metabase.util.performance :refer [get-in mapv not-empty some]]
   [metabase.warehouses.schema :as warehouses.schema]
   [next.jdbc :as next.jdbc])
  (:import
   (java.io File)
   (java.net MalformedURLException URL URLDecoder)
   (java.nio.charset StandardCharsets)
   (java.sql Connection DatabaseMetaData ResultSet ResultSetMetaData SQLException Statement Types)
   (java.time LocalDateTime OffsetDateTime OffsetTime ZonedDateTime ZoneOffset)
   (java.time.format DateTimeFormatter)
   (java.util Base64)
   (java.util.regex Pattern)))

(set! *warn-on-reflection* true)

(comment
  ;; method impls live in these namespaces.
  mysql.actions/keep-me
  mysql.ddl/keep-me)

(driver/register! :mysql, :parent #{:sql-jdbc ::like-escape-char-built-in/like-escape-char-built-in})

(defmethod driver/host-carrying-parameters :mysql
  [_driver]
  ;; the client fetches `serverSslCert` when it is a URL, and a `file:` URL naming a host other than localhost is
  ;; fetched over FTP
  ["serverSslCert"])

(defmethod driver/non-host-parameters :mysql
  [_driver]
  ["disableSslHostnameVerification" "localSocketAddress" "serverRsaPublicKeyFile" "serverTimezone"
   "tcpNoDelay" "trustServerCertificate" "useServerPrepStmts"])

(def ^:private ^:const min-supported-mysql-version 5.7)
(def ^:private ^:const min-supported-mariadb-version 10.2)

(defmethod driver/display-name :mysql [_] "MySQL")

(doseq [[feature supported?] {;; MySQL LIKE clauses are case-sensitive or not based on whether the collation of the
                              ;; server and the columns themselves. Since this isn't something we can really change in
                              ;; the query itself don't present the option to the users in the UI
                              :case-sensitivity-string-filter-options false
                              :connection-impersonation               true
                              :connection-impersonation-requires-role true
                              :describe-fields                        true
                              :convert-timezone                       true
                              :datetime-diff                          true
                              :full-join                              false
                              ;; Index sync is turned off across the application as it is not used ATM.
                              :index-info                             false
                              :index/fetch                            true
                              :index/standalone-create                true
                              :now                                    true
                              :percentile-aggregations                false
                              :persist-models                         true
                              :schemas                                false
                              :uploads                                true
                              :identifiers-with-spaces                true
                              :rename                                 true
                              :atomic-renames                         true
                              :expressions/integer                    true
                              :expressions/float                      true
                              :expressions/date                       true
                              :expressions/text                       true
                              :split-part                             true
                              ;; MySQL doesn't let you have lag/lead in the same part of a query as a `GROUP BY`; to
                              ;; fully support `offset` we need to do some kooky query transformations just for MySQL
                              ;; and make this work.
                              :window-functions/offset                false
                              :expression-literals                    true
                              :database-routing                       true
                              :metadata/table-existence-check         true
                              :transforms/python                      true
                              :transforms/table                       true
                              :transforms/testing                     true
                              :transforms/index-ddl                   true
                              :describe-default-expr                  true
                              :describe-is-nullable                   true
                              :describe-is-generated                  true
                              :workspace                              true}]
  (defmethod driver/database-supports? [:mysql feature] [_driver _feature _db] supported?))

(defmethod driver/qualified-name-components :mysql
  [_driver]
  ;; MySQL's "schema" doesn't exist; its "database" is what other engines call a schema and
  ;; what JDBC calls a catalog. We populate the `:db` AST slot (= SQLGlot `Table.catalog`)
  ;; with the connection's bound DB so workspace remap can record both canonical and iso
  ;; DB names on `TableRemapping` rows and the QP can rewrite identifiers across DBs.
  ;; Production SELECTs continue to emit unqualified `t` because the SQL compiler reads
  ;; the per-driver `quote-name` rules, not this multimethod.
  [:db])

;;; MySQL has no schema layer. Workspace remap stores `:db.table` -- the `:db`
;;; slot carries the connection's bound DB so cross-DB routing works. Production
;;; SELECTs emit unqualified `t` because the SQL compiler reads `quote-name`
;;; rules, not this multimethod.
(defmethod driver.sql/table-qualification-style :mysql
  [_driver]
  :table-qualification-style/db-table)

(defmethod driver.sql/db-slot-value :mysql
  [_driver database]
  ;; Details with both keys connect to `:dbname`, which is the one the admin form stores.
  ((some-fn (comp not-empty :dbname) (comp not-empty :db)) (:details database)))

(doseq [feature [:actions :actions/custom :actions/data-editing]]
  (defmethod driver/database-supports? [:mysql feature]
    [driver _feat _db]
    ;; Only supported for MySQL right now. Revise when a child driver is added.
    (= driver :mysql)))

(mu/defn- database-flavor :- [:maybe :string]
  ^String [database :- [:maybe [:or driver-api/schema.metadata.database ::warehouses.schema/database (mut/dissoc ::warehouses.schema/database.update :id)]]]
  ;; avoid trying `:dbms_version` if `:dbms-version` is present but `nil`; this will cause snake-hating-map warnings
  (when-let [k (some #(when (contains? database %)
                        %)
                     [:dbms-version
                      :dbms_version])]
    (get-in database [k :flavor])))

(mu/defn- connection-flavor :- :string
  ^String [^Connection conn :- (lib.schema.common/instance-of-class Connection)]
  (.. conn getMetaData getDatabaseProductName))

(defn mariadb?
  "Returns true if the database is MariaDB. Assumes the database has been synced so `:dbms_version` is present."
  [database]
  (= (database-flavor database) "MariaDB"))

(defn- mysql?
  "Returns true if the database is MySQL (not MariaDB).
   Returns true for unsynced databases (unknown flavor)."
  [db]
  (= "MySQL"
     (if-let [conn (:connection db)]
       (connection-flavor conn)
       (database-flavor db))))

(mu/defn- mariadb-connection?  :- :boolean
  "Returns true if the database is MariaDB."
  [conn :- (lib.schema.common/instance-of-class Connection)]
  (= (connection-flavor conn) "MariaDB"))

;; MariaDB doesn't have the JSON type at all, though `JSON` was introduced as an alias for LONGTEXT in 10.2.7.
(defmethod driver/database-supports? [:mysql :nested-field-columns]
  [_driver _feat db]
  (and (driver.common/json-unfolding-default db) (not (mariadb? db))))

(defmethod driver/database-supports? [:mysql :table-privileges]
  [_driver _feat _db]
  ;; Disabled completely due to errors when dealing with partial revokes (metabase#38499)
  false
  #_(and (= driver :mysql) (not (mariadb? db))))

(defmethod driver/database-supports? [:mysql :metadata/table-writable-check]
  [driver _feat db]
  (and (= driver :mysql)
       (mysql? db)))

(defmethod driver/database-supports? [:mysql :regex/lookaheads-and-lookbehinds]
  [driver _feat db]
  (and (= driver :mysql)
       (not (mariadb? db))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                             metabase.driver impls                                              |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- db-version [^DatabaseMetaData metadata]
  (Double/parseDouble
   (format "%d.%d" (.getDatabaseMajorVersion metadata) (.getDatabaseMinorVersion metadata))))

(defn- unsupported-version? [^DatabaseMetaData metadata]
  (let [mariadb? (= (.getDatabaseProductName metadata) "MariaDB")]
    (< (db-version metadata)
       (if mariadb?
         min-supported-mariadb-version
         min-supported-mysql-version))))

(defn- warn-on-unsupported-versions [driver details]
  (sql-jdbc.conn/with-connection-spec-for-testing-connection [jdbc-spec [driver details]]
    (sql-jdbc.execute/do-with-connection-with-options
     driver
     jdbc-spec
     nil
     (fn [^java.sql.Connection conn]
       (when (unsupported-version? (.getMetaData conn))
         (log/warn
          (u/format-color :red
                          (str "\n\n********************************************************************************\n"
                               (format
                                "WARNING: Metabase only officially supports MySQL %s/MariaDB %s and above."
                                min-supported-mysql-version
                                min-supported-mariadb-version)
                               "\n"
                               "All Metabase features may not work properly when using an unsupported version."
                               "\n********************************************************************************\n"))))))))

(defmethod driver/disallowed-connection-parameters :mysql
  [driver]
  (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver)
        [;; Lets the server read local files with `LOAD DATA LOCAL INFILE`
         "allowLocalInfile"
         ;; Lets the server read local files with `LOAD DATA LOCAL INFILE`
         "allowLoadLocalInfile"
         ;; Lets `LOAD DATA LOCAL INFILE` fetch URLs
         "allowUrlInLocalInfile"
         ;; Deserializes Java objects sent by the server
         "autoDeserialize"
         ;; Reads a local file
         "serverRSAPublicKeyFile"
         ;; Lets the server read local files under a chosen path with `LOAD DATA LOCAL INFILE`
         "allowLoadLocalInfileInPath"
         ;; Sends environment variables
         "credentialType"]))

(defmethod driver/can-connect? :mysql
  [driver details]
  ;; delegate to parent method to check whether we can connect; if so, check if it's an unsupported version and issue
  ;; a warning if it is
  (driver/validate-db-details! driver details)
  (when ((get-method driver/can-connect? :sql-jdbc) driver details)
    (warn-on-unsupported-versions driver details)
    true))

(declare table-names->privileges)
(declare privilege-grants-for-user)

(defmethod sql-jdbc.sync/current-user-table-privileges :mysql
  [_driver conn-spec & {:as _options}]
  ;; MariaDB doesn't allow users to query the privileges of roles a user might have (unless they have select privileges
  ;; for the mysql database), so we can't query the full privileges of the current user.
  (when-not (some-> conn-spec :connection mariadb-connection?)
    (let [sql->tuples (fn [sql] (drop 1 (jdbc/query conn-spec sql {:as-arrays? true})))
          db-name     (ffirst (sql->tuples "SELECT DATABASE()"))
          table-names (map first (sql->tuples "SHOW TABLES"))]
      (for [[table-name privileges] (table-names->privileges (privilege-grants-for-user conn-spec "CURRENT_USER()")
                                                             db-name
                                                             table-names)]
        {:role   nil
         :schema nil
         :table  table-name
         :select (contains? privileges :select)
         :update (contains? privileges :update)
         :insert (contains? privileges :insert)
         :delete (contains? privileges :delete)}))))

(def default-ssl-cert-details
  "Server SSL certificate chain, in PEM format."
  {:name         "ssl-cert"
   :display-name (deferred-tru "Server SSL certificate chain")
   :placeholder  ""
   :visible-if   {"ssl" true}})

(defmethod driver/connection-properties :mysql
  [_]
  (->>
   [{:type :group
     :container-style ["grid" "3fr 1fr"]
     :fields [driver.common/default-host-details
              (assoc driver.common/default-port-details :placeholder 3306)]}
    driver.common/default-dbname-details
    driver.common/default-user-details
    (driver.common/auth-provider-options #{:aws-iam})
    (assoc driver.common/default-password-details
           :visible-if {"use-auth-provider" false})
    driver.common/default-role-details
    driver.common/cloud-ip-address-info
    {:type :group
     :container-style ["component" "backdrop"]
     :fields [driver.common/default-ssl-details
              default-ssl-cert-details
              driver.common/ssh-tunnel-preferences]}
    driver.common/advanced-options-start
    driver.common/json-unfolding
    (assoc driver.common/additional-options
           :placeholder  "tinyInt1isBit=false")
    driver.common/default-advanced-options]
   (into [] (mapcat u/one-or-many))))

(defmethod sql.qp/add-interval-honeysql-form :mysql
  [driver hsql-form amount unit]
  (h2x/add-interval-honeysql-form driver hsql-form amount unit))

;; MySQL has CTEs from 8.0. MariaDB is always on. Unknown version means off.
(defmethod driver/database-supports? [:mysql :stage-ctes]
  [_driver _feature db]
  (boolean (or (mariadb? db)
               (some-> db :dbms-version :semantic-version (driver.u/semantic-version-gte [8])))))

;; now() returns current timestamp in seconds resolution; now(6) returns it in nanosecond resolution
(defmethod sql.qp/current-datetime-honeysql-form :mysql
  [driver]
  (h2x/current-datetime-honeysql-form driver))

(defmethod driver/humanize-connection-error-message :mysql
  [_ messages]
  (let [message (first messages)]
    (condp re-matches message
      #"^Communications link failure\s+The last packet sent successfully to the server was 0 milliseconds ago. The driver has not received any packets from the server.$"
      :cannot-connect-check-host-and-port

      #"^Unknown database .*$"
      :database-name-incorrect

      #"Access denied for user.*$"
      :username-or-password-incorrect

      #"Must specify port after ':' in connection string"
      :invalid-hostname

      ;; else
      message)))

;; the JDBC-spec variant is still needed so the audit/app-db path can reuse it without a driver pool
#_{:clj-kondo/ignore [:deprecated-var]}
(defmethod sql-jdbc.sync/db-default-timezone :mysql
  [_ spec]
  (let [sql                                    (str "SELECT @@GLOBAL.time_zone AS global_tz,"
                                                    " @@system_time_zone AS system_tz,"
                                                    " time_format("
                                                    "   timediff("
                                                    "      now(), convert_tz(now(), @@GLOBAL.time_zone, '+00:00')"
                                                    "   ),"
                                                    "   '%H:%i'"
                                                    " ) AS 'offset';")
        [{:keys [global_tz system_tz offset]}] (jdbc/query spec sql)
        the-valid-id                           (fn [zone-id]
                                                 (when zone-id
                                                   (try
                                                     (.getId (t/zone-id zone-id))
                                                     (catch Throwable _))))]
    (or
     ;; if global timezone ID is 'SYSTEM', then try to use the system timezone ID
     (when (= global_tz "SYSTEM")
       (the-valid-id system_tz))
     ;; otherwise try to use the global ID
     (the-valid-id global_tz)
     ;; failing that, calculate the offset between now in the global timezone and now in UTC. Non-negative offsets
     ;; don't come back with `+` so add that if needed
     (if (str/starts-with? offset "-")
       offset
       (str \+ offset)))))

(defmethod driver/db-start-of-week :mysql
  [_]
  :sunday)

(defmethod driver/rename-tables!* :mysql
  [driver db-id sorted-rename-map]
  ;; `with-quoting` is what binds the dialect: a bare `sql/format-entity` leaves it nil, and
  ;; then HoneySQL's quote fn is `identity` and every identifier goes out raw
  (let [rename-clauses (quoting/with-quoting driver
                         (doall
                          (map (fn [[from-table to-table]]
                                 (str (sql/format-entity (quoting/dot-qualified from-table))
                                      " TO "
                                      (sql/format-entity (quoting/dot-qualified to-table))))
                               sorted-rename-map)))
        sql (str "RENAME TABLE " (str/join ", " rename-clauses))]
    (sql-jdbc.execute/do-with-connection-with-options
     :mysql
     db-id
     nil
     (fn [^java.sql.Connection conn]
       (jdbc/execute! {:connection conn} [sql])))))

;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           metabase.driver.sql impls                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod driver.sql/json-field-length :mysql
  [_ json-field-identifier]
  [:length [:cast json-field-identifier :char]])

(defmethod sql.qp/unix-timestamp->honeysql [:mysql :seconds] [_ _ expr]
  (h2x/with-database-type-info [:from_unixtime expr] "datetime"))

(defmethod sql.qp/cast-temporal-string [:mysql :Coercion/ISO8601->DateTime]
  [_driver _coercion-strategy expr]
  (h2x/->datetime expr))

(defmethod sql.qp/cast-temporal-string [:mysql :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  (h2x/with-database-type-info [:convert expr [:raw "DATETIME"]] "datetime"))

(defmethod sql.qp/cast-temporal-byte [:mysql :Coercion/YYYYMMDDHHMMSSBytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/YYYYMMDDHHMMSSString->Temporal expr))

(defmethod sql.qp/cast-temporal-byte [:mysql :Coercion/ISO8601Bytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/ISO8601->DateTime expr))

(defn- date-format [format-str expr]
  [:date_format expr (h2x/literal format-str)])

(defn- str-to-date
  "From the dox:

  > STR_TO_DATE() returns a DATETIME value if the format string contains both date and time parts, or a DATE or TIME
  > value if the string contains only date or time parts.

  See https://dev.mysql.com/doc/refman/8.0/en/date-and-time-functions.html#function_date-format for a list of format
  specifiers."
  [format-str expr]
  (let [contains-date-parts? (some #(str/includes? format-str %)
                                   ["%a" "%b" "%c" "%D" "%d" "%e" "%j" "%M" "%m" "%U"
                                    "%u" "%V" "%v" "%W" "%w" "%X" "%x" "%Y" "%y"])
        contains-time-parts? (some #(str/includes? format-str %)
                                   ["%f" "%H" "%h" "%I" "%i" "%k" "%l" "%p" "%r" "%S" "%s" "%T"])
        database-type        (cond
                               (and contains-date-parts? (not contains-time-parts?)) "date"
                               (and contains-time-parts? (not contains-date-parts?)) "time"
                               :else                                                 "datetime")]
    (-> [:str_to_date expr (h2x/literal format-str)]
        (h2x/with-database-type-info database-type))))

(defmethod sql.qp/integer-dbtype :mysql
  [_]
  :signed)

(defmethod sql.qp/->honeysql [:mysql :split-part]
  [driver [_ _opts text divider position]]
  (let [text (sql.qp/->honeysql driver text)
        div  (sql.qp/->honeysql driver divider)
        pos  (sql.qp/->honeysql driver position)]
    [:case
     ;; non-positive position
     [:< pos 1]
     ""
     ;; position greater than number of parts
     [:> pos
      [:+ 1
       [:floor
        [:/
         [:- [:length text]
          [:length [:replace text div ""]]]
         [:length div]]]]]
     ""
     ;; This needs some explanation.
     ;; The inner substring_index returns the string up to the `pos` instance of `div`
     ;; The outer substring_index returns the string from the last instance of `div` to the end
     :else
     [:substring_index
      [:substring_index text div pos]
      div -1]]))

;; MySQL/MariaDB `CAST` does not accept `TEXT` as a target type — the string cast target is
;; `CHAR`.
;;
;; Cast to `CHAR`, a `BIT` value gives its raw bytes, not digits. Under some collations (`utf8mb4_0900_ai_ci`,
;; `utf8mb4_unicode_ci`) the bytes 0x00 and 0x01 also compare equal, so `GROUP BY CAST(bit_col AS CHAR)` merges
;; true and false. Adding 0 first makes the value a number, which casts to its decimal digits ("0", "1", "255").
;; A Boolean on MySQL is a `BIT`, a `TINYINT(1)` or a comparison, and each of them gives the same digits with `+ 0`.
(defn- boolean-expression?
  "Whether `expr` is an MBQL expression of a Boolean type. A HoneySQL form or a driver's own clause is not one."
  [expr]
  (and (vector? expr)
       (simple-keyword? (first expr))
       (map? (second expr))
       (driver-api/expression-type-of? expr :type/Boolean)))

(defmethod sql.qp/->honeysql [:mysql ::sql.qp/cast-to-text]
  [driver [_ {:keys [database-type]} expr]]
  (let [compiled (sql.qp/->honeysql driver expr)]
    (h2x/maybe-cast "char" (if (or (= "bit" (some-> database-type u/lower-case-en))
                                   (boolean-expression? expr))
                             [:+ compiled [:inline 0]]
                             compiled))))

(defmethod sql.qp/->honeysql [:mysql :regex-match-first]
  [driver [_ _opts arg pattern]]
  [:regexp_substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver pattern)])

(defmethod sql.qp/->honeysql [:mysql :length]
  [driver [_ _opts arg]]
  [:char_length (sql.qp/->honeysql driver arg)])

(def ^:private database-type->mysql-cast-type-name
  "MySQL supports the ordinary SQL standard database type names for actual type stuff but not for coercions, sometimes.
  If it doesn't support the ordinary SQL standard type, then we coerce it to a different type that MySQL does support here"
  {"integer"          "signed"
   "text"             "char"
   ;; MySQL decimal defaults to 0 decimal places, so cast it as a double
   ;; See https://dev.mysql.com/doc/refman/8.4/en/fixed-point-types.html
   "decimal"          "double"
   "double precision" "double"
   "bigint"           "unsigned"})

(defn- regexp-replace-supported?
  "False when the query's database is a MySQL older than 8.0.4, which has no `REGEXP_REPLACE`."
  []
  (let [version (when (driver-api/initialized?)
                  (-> (driver-api/database (driver-api/metadata-provider)) :dbms-version :semantic-version))]
    (or (nil? version)
        (driver.u/semantic-version-gte version [8 0 4]))))

(defmethod sql.qp/json-query :mysql
  [_driver unwrapped-identifier stored-field]
  {:pre [(h2x/identifier? unwrapped-identifier)]}
  (letfn [(handle-name [x] (str "\"" (if (number? x) (str x) (name x)) "\""))]
    (let [field-type            (:database-type stored-field)
          field-type            (get database-type->mysql-cast-type-name field-type field-type)
          nfc-path              (:nfc-path stored-field)
          parent-identifier     (sql.qp.u/nfc-field->parent-identifier unwrapped-identifier stored-field)
          jsonpath-query        (format "$.%s" (str/join "." (map handle-name (rest nfc-path))))
          json-extract+jsonpath [:json_unquote [:json_extract parent-identifier jsonpath-query]]]
      (case (u/lower-case-en field-type)
        "timestamp" (if (regexp-replace-supported?)
                      [:convert
                       [:regexp_replace
                        [:regexp_replace
                         [:regexp_replace json-extract+jsonpath "^(.{16})([+-]|Z|$)" "$1:00$2"]
                         "([+-][0-9]{2}:[0-9]{2}):00$"
                         "$1"]
                        "(Z|-00:00)$"
                        "+00:00"]
                       [:raw "DATETIME(6)"]]
                      [:convert
                       [:str_to_date json-extract+jsonpath "\"%Y-%m-%dT%T.%fZ\""]
                       [:raw "DATETIME"]])

        "boolean" json-extract+jsonpath

        ;; in older versions of MySQL you can't do `convert(<string>, double)` or `cast(<string> AS double)` which is
        ;; equivalent; instead you can do `<string> + 0.0` =(
        ("float" "double") [:+ json-extract+jsonpath [:inline 0.0]]

        ;; CONVERT's target type cannot be a quoted identifier, so a `database-type` that isn't a plain type name
        ;; (the same rule as [[h2x/cast]]) cannot be spliced into the SQL safely — reject it instead
        (do
          (when-not (h2x/raw-type-name? field-type)
            (throw (ex-info (format "Invalid database type for MySQL CONVERT: %s" (pr-str field-type))
                            {:type          driver-api/qp.error-type.invalid-query
                             :database-type field-type})))
          [:convert json-extract+jsonpath [:raw (u/upper-case-en field-type)]])))))

(defmethod sql.qp/->honeysql [:mysql :field]
  [driver [_ opts id-or-name :as mbql-clause]]
  (let [stored-field  (when (integer? id-or-name)
                        (driver-api/field (driver-api/metadata-provider) id-or-name))
        parent-method (get-method sql.qp/->honeysql [:sql :field])
        honeysql-expr (parent-method driver mbql-clause)]
    (cond
      (not (driver-api/json-field? stored-field))
      honeysql-expr

      (::sql.qp/forced-alias opts)
      (h2x/identifier :field-alias (driver-api/qp.add.source-alias opts))

      ;; The field is referenced through a join (source-table is a join-alias
      ;; string). The join target is compiled as a subquery that already
      ;; projects this nfc column with JSON extraction applied — reference the
      ;; projected column directly instead of re-applying extraction, which
      ;; would derive the wrong column name through nested projections. (#73198)
      (string? (driver-api/qp.add.source-table opts))
      honeysql-expr

      :else
      (match/replace-all honeysql-expr
        #'h2x/identifier? (sql.qp/json-query :mysql &match stored-field)))))

;; Since MySQL doesn't have date_trunc() we fake it by formatting a date to an appropriate string and then converting
;; back to a date. See http://dev.mysql.com/doc/refman/5.6/en/date-and-time-functions.html#function_date-format for an
;; explanation of format specifiers
;; this will generate a SQL statement casting the TIME to a DATETIME so date_format doesn't fail:
;; date_format(CAST(mytime AS DATETIME), '%Y-%m-%d %H') AS mytime
(defn- trunc-with-format [format-str expr]
  (str-to-date format-str (date-format format-str (h2x/->datetime expr))))

(defmethod sql.qp/date [:mysql :minute]
  [_driver _unit expr]
  (let [format-str (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
                     "%H:%i"
                     "%Y-%m-%d %H:%i")]
    (trunc-with-format format-str expr)))

(defmethod sql.qp/date [:mysql :hour]
  [_driver _unit expr]
  (let [format-str (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
                     "%H"
                     "%Y-%m-%d %H")]
    (trunc-with-format format-str expr)))

(defmethod sql.qp/date [:mysql :default]         [_ _ expr] expr)
(defmethod sql.qp/date [:mysql :minute-of-hour]  [_ _ expr] (h2x/minute expr))
(defmethod sql.qp/date [:mysql :hour-of-day]     [_ _ expr] (h2x/hour expr))
(defmethod sql.qp/date [:mysql :day-of-month]    [_ _ expr] [:dayofmonth expr])
(defmethod sql.qp/date [:mysql :day-of-year]     [_ _ expr] [:dayofyear expr])
(defmethod sql.qp/date [:mysql :month-of-year]   [_ _ expr] (h2x/month expr))
(defmethod sql.qp/date [:mysql :quarter-of-year] [_ _ expr] (h2x/quarter expr))

(defmethod sql.qp/date [:mysql :day-of-week]
  [driver _unit expr]
  (sql.qp/adjust-day-of-week driver [:dayofweek expr]))

(defn- temporal-cast [type expr]
  ;; mysql does not allow casting to timestamp
  (if (= "date" (u/lower-case-en type))
    (h2x/maybe-cast "date" expr)
    (h2x/maybe-cast "datetime" expr)))

(defmethod sql.qp/date [:mysql :day]
  [_ _ expr]
  (if (h2x/is-of-type? expr "date")
    expr
    (->> (h2x/with-database-type-info [:date expr] "date")
         (temporal-cast (h2x/database-type expr)))))

;; To convert a YEARWEEK (e.g. 201530) back to a date you need tell MySQL which day of the week to use,
;; because otherwise as far as MySQL is concerned you could be talking about any of the days in that week
(defmethod sql.qp/date [:mysql :week]
  [_ _ expr]
  (let [extract-week-fn (fn [expr]
                          (str-to-date "%X%V %W"
                                       (h2x/concat [:yearweek expr]
                                                   (h2x/literal " Sunday"))))]
    (->> (sql.qp/adjust-start-of-week :mysql extract-week-fn expr)
         (temporal-cast (h2x/database-type expr)))))

(defmethod sql.qp/date [:mysql :week-of-year-iso] [_ _ expr] (h2x/week expr 3))

(defmethod sql.qp/date [:mysql :month]
  [_ _ expr]
  (->> (str-to-date "%Y-%m-%d" (h2x/concat (date-format "%Y-%m" expr) (h2x/literal "-01")))
       (temporal-cast (h2x/database-type expr))))

;; Truncating to a quarter is trickier since there aren't any format strings.
;; See the explanation in the H2 driver, which does the same thing but with slightly different syntax.
(defmethod sql.qp/date [:mysql :quarter]
  [_ _ expr]
  (->> (str-to-date "%Y-%m-%d"
                    (h2x/concat (h2x/year expr)
                                (h2x/literal "-")
                                (h2x/- (h2x/* (h2x/quarter expr)
                                              3)
                                       2)
                                (h2x/literal "-01")))
       (temporal-cast (h2x/database-type expr))))

(defmethod sql.qp/date [:mysql :year]
  [_ _ expr]
  (->> (h2x/with-database-type-info [:makedate (h2x/year expr) (sql.qp/inline-num 1)] "date")
       (temporal-cast (h2x/database-type expr))))

(defmethod sql.qp/->honeysql [:mysql :convert-timezone]
  [driver [_ _opts arg target-timezone source-timezone]]
  (let [expr       (sql.qp/->honeysql driver arg)
        timestamp? (or (sql.qp.u/field-with-tz? arg)
                       (h2x/is-of-type? expr "timestamp"))]
    (sql.u/validate-convert-timezone-args timestamp? target-timezone source-timezone)
    (h2x/with-database-type-info
     [:convert_tz expr
      (sql.qp/->honeysql driver (or source-timezone (driver-api/results-timezone-id)))
      (sql.qp/->honeysql driver target-timezone)]
     "datetime")))

(defn- timestampdiff-dates [unit x y]
  [:timestampdiff [:raw (name unit)] (h2x/->date x) (h2x/->date y)])

(defn- timestampdiff [unit x y]
  [:timestampdiff [:raw (name unit)] x y])

(defmethod sql.qp/datetime-diff [:mysql :year]    [_driver _unit x y] (timestampdiff-dates :year x y))
(defmethod sql.qp/datetime-diff [:mysql :quarter] [_driver _unit x y] (timestampdiff-dates :quarter x y))
(defmethod sql.qp/datetime-diff [:mysql :month]   [_driver _unit x y] (timestampdiff-dates :month x y))
(defmethod sql.qp/datetime-diff [:mysql :week]    [_driver _unit x y] (timestampdiff-dates :week x y))
(defmethod sql.qp/datetime-diff [:mysql :day]     [_driver _unit x y] [:datediff y x])
(defmethod sql.qp/datetime-diff [:mysql :hour]    [_driver _unit x y] (timestampdiff :hour x y))
(defmethod sql.qp/datetime-diff [:mysql :minute]  [_driver _unit x y] (timestampdiff :minute x y))
(defmethod sql.qp/datetime-diff [:mysql :second]  [_driver _unit x y] (timestampdiff :second x y))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         metabase.driver.sql-jdbc impls                                         |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod sql-jdbc.sync/database-type->base-type :mysql
  [_ database-type]
  ({:BIGINT     :type/BigInteger
    :BINARY     :type/*
    :BIT        :type/Boolean
    :BLOB       :type/*
    :CHAR       :type/Text
    :DATE       :type/Date
    :DATETIME   :type/DateTime
    :DECIMAL    :type/Decimal
    :DOUBLE     :type/Float
    :ENUM       :type/MySQLEnum
    :FLOAT      :type/Float
    :INT        :type/Integer
    :INTEGER    :type/Integer
    :LONGBLOB   :type/*
    :LONGTEXT   :type/Text
    :MEDIUMBLOB :type/*
    :MEDIUMINT  :type/Integer
    :MEDIUMTEXT :type/Text
    :NUMERIC    :type/Decimal
    :REAL       :type/Float
    :SET        :type/*
    :SMALLINT   :type/Integer
    :TEXT       :type/Text
    :TIME       :type/Time
    :TIMESTAMP  :type/DateTimeWithLocalTZ ; stored as UTC in the database
    :TINYBLOB   :type/*
    :TINYINT    :type/Integer
    :TINYTEXT   :type/Text
    :VARBINARY  :type/*
    :VARCHAR    :type/Text
    :YEAR       :type/Integer
    :JSON       :type/JSON}
   ;; strip off " UNSIGNED" from end if present
   (keyword (str/replace (name database-type) #"\sUNSIGNED$" ""))))

(defmethod sql-jdbc.sync/column->semantic-type :mysql
  [_ database-type _]
  ;; More types to be added when we start caring about them
  (case database-type
    "JSON"  :type/SerializedJSON
    nil))

(def ^:private default-connection-args
  "Map of args for the MySQL/MariaDB JDBC connection string."
  {;; 0000-00-00 dates are valid in MySQL; convert these to `null` when they come back because they're illegal in Java
   :zeroDateTimeBehavior "convertToNull"
   ;; Force UTF-8 encoding of results
   :useUnicode           true
   :characterEncoding    "UTF8"
   :characterSetResults  "UTF8"
   ;; GZIP compress packets sent between Metabase server and MySQL/MariaDB database
   :useCompression       true
   ;; record transaction isolation level and auto-commit locally, and avoid hitting the DB if we do something like
   ;; `.setTransactionIsolation()` to something we previously set it to. Since we do this every time we run a
   ;; query (see [[metabase.driver.sql-jdbc.execute/set-best-transaction-level!]]) this should speed up things a bit by
   ;; removing that overhead. See also
   ;; https://dev.mysql.com/doc/connector-j/en/connector-j-connp-props-performance-extensions.html#cj-conn-prop_useLocalSessionState
   ;; and #44507
   :useLocalSessionState true
   ;; A `nil` catalog passed to `DatabaseMetaData.getTables` must mean "the current (bound) database",
   ;; NOT "every database the user has privileges on". `active-tables` (and `describe-database` generally)
   ;; relies on this: it passes `nil` for the catalog and trusts the driver to scope results to the
   ;; connected DB. This is the MariaDB 2.x default, but pin it explicitly so that (a) the contract is
   ;; documented where the next person bumping the driver will see it, and (b) a future driver upgrade
   ;; can't silently flip the default to `false` and widen sync to sibling databases — Connector/J 8.x,
   ;; for instance, defaults this to `false`. Pinning `true` is also why we must pass `nil` rather than
   ;; `(.getCatalog conn)`: on Vitess/PlanetScale replica connections getCatalog returns the routing-
   ;; qualified `<db>@replica`, which never matches the bare `TABLE_SCHEMA`. See #75929.
   :nullCatalogMeansCurrent true})

(defn- maybe-add-program-name-option [jdbc-spec additional-options-map]
  ;; connectionAttributes (if multiple) are separated by commas, so values that contain spaces are OK, so long as they
  ;; don't contain a comma; our mb-version-and-process-identifier shouldn't contain one, but just to be on the safe side
  (let [set-prog-nm-fn (fn []
                         (let [prog-name (str/replace driver-api/mb-version-and-process-identifier "," "_")]
                           (assoc jdbc-spec :connectionAttributes (str "program_name:" prog-name))))]
    (if-let [conn-attrs (get additional-options-map "connectionAttributes")]
      (if (str/includes? conn-attrs "program_name")
        jdbc-spec ; additional-options already includes the program_name; don't set it here
        (set-prog-nm-fn))
      (set-prog-nm-fn)))) ; additional-options did not contain connectionAttributes at all; set it

(defn- set-local-infile
  "Pin `allowLocalInfile` to `allowed?` on `spec`'s connection string.

  Appending is what makes this stick: the driver lets URL parameters override connection `Properties`, and lets a later
  duplicate parameter override an earlier one, so this only wins if it comes after `:additional-options`."
  [spec allowed?]
  (sql-jdbc.common/handle-additional-options spec {:additional-options (str "allowLocalInfile=" allowed?)}))

(defn- ssl-cert-url-local-path
  "The local path a `file:` URL reads, or nil if `url` reads from somewhere else. A `file:` URL naming any host but
  `localhost` is fetched over FTP."
  [^URL url]
  (when (and (= "file" (.getProtocol url))
             (#{"" "localhost"} (u/lower-case-en (.getHost url))))
    ;; the URL path is percent-encoded, but a `+` in it is a literal `+`
    (URLDecoder/decode (str/replace (.getPath url) "+" "%2B") "UTF-8")))

(defn- ensure-ssl-cert-readable!
  "Throw unless `readable-paths` allows what the client reads for `ssl-cert`. Mirrors the client's own reading of
  `serverSslCert`: inline PEM only when it starts with exactly `-----BEGIN CERTIFICATE-----`, a classpath resource
  with `classpath:`, then a URL if it parses as one, and only otherwise a file on the Metabase host. A `file:` URL
  reads its local path; any other URL reads from outside the allowlist, so is allowed only if every path is."
  [^String ssl-cert]
  (when-not (or (str/starts-with? ssl-cert "-----BEGIN CERTIFICATE-----")
                (str/starts-with? ssl-cert "classpath:"))
    (if-let [url (try (URL. ssl-cert) (catch MalformedURLException _ nil))]
      (when-not (driver-api/readable-path? (or (ssl-cert-url-local-path url) "/"))
        (throw (ex-info (tru "Reading from path is disallowed: {0}" ssl-cert)
                        {:file-path ssl-cert, :access :read, :status-code 400})))
      (driver-api/ensure-readable-path! ssl-cert))))

(defmethod sql-jdbc.conn/connection-details->spec :mysql
  [_ {ssl? :ssl, :keys [additional-options ssl-cert auth-provider], :as details}]
  ;; In versions older than 0.32.0 the MySQL driver did not correctly save `ssl?` connection status. Users worked
  ;; around this by including `useSSL=true`. Check if that's there, and if it is, assume SSL status. See #9629
  ;;
  ;; TODO - should this be fixed by a data migration instead?
  (let [addl-opts-map (sql-jdbc.common/additional-options->map additional-options :url "=" false)
        use-iam?      (= (some-> auth-provider keyword) :aws-iam)
        ssl?          (or ssl? (= "true" (get addl-opts-map "useSSL")))
        ssl-cert?     (and ssl? (some? ssl-cert))]
    (when (and ssl? (not (contains? addl-opts-map "trustServerCertificate")))
      (log/info "You may need to add 'trustServerCertificate=true' to the additional connection options to connect with SSL."))
    (when (and use-iam? (not ssl?))
      (throw (ex-info "You must enable SSL in order to use AWS IAM authentication" {})))
    (when (and ssl-cert? (string? ssl-cert))
      (ensure-ssl-cert-readable! ssl-cert))
    (when (and use-iam?
               (contains? addl-opts-map "sslMode")
               (not= (get addl-opts-map "sslMode") "VERIFY_CA"))
      (throw (ex-info "sslMode must be VERIFY_CA in order to use AWS IAM authentication" {})))
    (merge
     default-connection-args
     ;; newer versions of MySQL will complain if you don't specify this when not using SSL
     {:useSSL (boolean ssl?)}
     (let [details (cond-> details
                     ssl-cert?
                     (set/rename-keys {:ssl-cert :serverSslCert})

                     use-iam?
                     (->
                      (assoc :subprotocol "aws-wrapper:mysql"
                             :classname "software.amazon.jdbc.ds.AwsWrapperDataSource"
                             :sslMode "VERIFY_CA"
                             :wrapperPlugins "iam")
                      (dissoc :auth-provider :use-auth-provider))

                     true
                     (-> (set/rename-keys {:dbname :db})
                         (dissoc :ssl)))]
       (-> (driver-api/spec :mysql details)
           (maybe-add-program-name-option addl-opts-map)
           (sql-jdbc.common/handle-additional-options details)
           (set-local-infile false))))))

(defmethod sql-jdbc.sync/active-tables :mysql
  [& args]
  ;; Pass `nil` for the catalog filter (the default). Our MySQL/MariaDB JDBC driver defaults to
  ;; `nullCatalogMeansCurrent=true`, so a `nil` catalog already scopes `getTables()` to the connection's
  ;; current (bound) database — it does NOT enumerate every DB the user can read.
  ;;
  ;; Do NOT pass `(.getCatalog conn)` here. On PlanetScale/Vitess connections made with *replica*
  ;; credentials (or any `<db>@replica`-targeted connection), `SELECT DATABASE()` — which backs
  ;; `getCatalog()` — returns the routing-qualified name `<db>@replica`. The driver compiles a non-nil
  ;; catalog into `WHERE TABLE_SCHEMA = '<db>@replica'`, but `information_schema` stores the bare
  ;; `TABLE_SCHEMA = '<db>'`, so the filter matches nothing and sync sees an empty database. The `@replica`
  ;; suffix is a Vitess routing directive, not part of the schema name, so it can never equal a real
  ;; `TABLE_SCHEMA`. See #75929. (Verified against live PlanetScale: nil → 3 tables, getCatalog → 0.)
  ;;
  ;; (If no database is bound, current-DB scoping resolves to nothing and `getTables` returns zero tables;
  ;; this fails safe and is unreachable in practice since a MySQL Database always has `:dbname`.)
  (apply sql-jdbc.sync/post-filtered-active-tables args))

(defmethod sql-jdbc.sync/excluded-schemas :mysql
  [_]
  #{"INFORMATION_SCHEMA"})

(defmethod sql.qp/quote-style :mysql [_] :mysql)

;; If this fails you need to load the timezone definitions from your system into MySQL; run the command
;;
;;    `mysql_tzinfo_to_sql /usr/share/zoneinfo | mysql -u root mysql`
;;
;; See https://dev.mysql.com/doc/refman/5.7/en/time-zone-support.html for details
;;
(defmethod sql-jdbc.execute/set-timezone-sql :mysql
  [_]
  "SET @@session.time_zone = %s;")

(defmethod sql-jdbc.execute/set-parameter [:mysql OffsetTime]
  [driver ps i t]
  ;; convert to a LocalTime so MySQL doesn't get F U S S Y
  (sql-jdbc.execute/set-parameter driver ps i (t/local-time (t/with-offset-same-instant t (t/zone-offset 0)))))

;; Regardless of session timezone it seems to be the case that OffsetDateTimes get normalized to UTC inside MySQL
;;
;; Since MySQL TIMESTAMPs aren't timezone-aware this means comparisons are done between timestamps in the report
;; timezone and the local datetime portion of the parameter, in UTC. Bad!
;;
;; Convert it to a LocalDateTime, in the report timezone, so comparisons will work correctly.
;;
;; See also — https://dev.mysql.com/doc/refman/5.5/en/datetime.html
;;
;; TIMEZONE FIXME — not 100% sure this behavior makes sense
(defmethod sql-jdbc.execute/set-parameter [:mysql OffsetDateTime]
  [driver ^java.sql.PreparedStatement ps ^Integer i t]
  (let [zone   (t/zone-id (driver-api/results-timezone-id))
        offset (.. zone getRules (getOffset (t/instant t)))
        t      (t/local-date-time (t/with-offset-same-instant t offset))]
    (sql-jdbc.execute/set-parameter driver ps i t)))

;; MySQL TIMESTAMPS are actually TIMESTAMP WITH LOCAL TIME ZONE, i.e. they are stored normalized to UTC when stored.
;; However, MySQL returns them in the report time zone in an effort to make our lives horrible.
(defmethod sql-jdbc.execute/read-column-thunk [:mysql Types/TIMESTAMP]
  [_ ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  ;; Check and see if the column type is `TIMESTAMP` (as opposed to `DATETIME`, which is the equivalent of
  ;; LocalDateTime), and normalize it to a UTC timestamp if so.
  (if (= (.getColumnTypeName rsmeta i) "TIMESTAMP")
    (fn read-timestamp-thunk []
      (when-let [t (.getObject rs i LocalDateTime)]
        (t/with-offset-same-instant (t/offset-date-time t (t/zone-id (driver-api/results-timezone-id))) (t/zone-offset 0))))
    (fn read-datetime-thunk []
      (.getObject rs i LocalDateTime))))

;; Results of `timediff()` might come back as negative values, or might come back as values that aren't valid
;; `LocalTime`s e.g. `-01:00:00` or `25:00:00`.
;;
;; There is currently no way to tell whether the column is the result of a `timediff()` call (i.e., a duration) or a
;; normal `LocalTime` -- JDBC doesn't have interval/duration type enums. `java.time.LocalTime`only accepts values of
;; hour between 0 and 23 (inclusive). The MariaDB JDBC driver's implementations of `(.getObject rs i
;; java.time.LocalTime)` will throw Exceptions in these cases.
;;
;; Thus we should attempt to fetch temporal results the normal way and fall back to string representations for cases
;; where the values are unparseable.
(defmethod sql-jdbc.execute/read-column-thunk [:mysql Types/TIME]
  [driver ^ResultSet rs rsmeta ^Integer i]
  (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk [:sql-jdbc Types/TIME]) driver rs rsmeta i)]
    (fn read-time-thunk []
      (try
        (parent-thunk)
        (catch Throwable _
          (.getString rs i))))))

;; Mysql 8.1+ returns results of YEAR(..) function having a YEAR type. In Mysql 8.0.33, return value of that function
;; has an integral type. Let's make the returned values consistent over mysql versions.
;; Context: https://dev.mysql.com/doc/connector-j/en/connector-j-YEAR.html
(defmethod sql-jdbc.execute/read-column-thunk [:mysql Types/DATE]
  [driver ^ResultSet rs ^ResultSetMetaData rsmeta ^Integer i]
  (if (= "YEAR" (.getColumnTypeName rsmeta i))
    (fn read-time-thunk []
      (when-let [x (.getObject rs i)]
        (.getYear (.toLocalDate ^java.sql.Date x))))
    (let [parent-thunk ((get-method sql-jdbc.execute/read-column-thunk [:sql-jdbc Types/DATE]) driver rs rsmeta i)]
      parent-thunk)))

(defn- format-offset [t]
  (let [offset (t/format "ZZZZZ" (t/zone-offset t))]
    (if (= offset "Z")
      "UTC"
      offset)))

(defn- utf8-string-literal
  "A MySQL string literal for `s`, written as a character set introducer plus a hex literal so its value does not
  depend on the session's `NO_BACKSLASH_ESCAPES` setting. This has to be a *literal* rather than
  `CONVERT(UNHEX(...) USING utf8mb4)`: a literal keeps coercibility `COERCIBLE` and so takes on the collation of
  whatever it is compared against, while `CONVERT` is `IMPLICIT` and makes every comparison against a column whose
  collation differs from the connection's fail with `Illegal mix of collations`."
  [^String s]
  (format "_utf8mb4 X'%s'" (codecs/bytes->hex (.getBytes s "UTF-8"))))

(defmethod sql.qp/inline-value [:mysql String]
  [_driver ^String s]
  ;; MySQL's interpretation of backslashes in quoted literals depends on `NO_BACKSLASH_ESCAPES`. Use a hex literal so
  ;; both the safety and the value of the resulting string are independent of the session's SQL mode.
  (utf8-string-literal s))

(defmethod sql.qp/inline-value [:mysql OffsetTime]
  [_ t]
  ;; MySQL doesn't support timezone offsets in literals so pass in a local time literal wrapped in a call to convert
  ;; it to the appropriate timezone
  (format "convert_tz('%s', '%s', @@session.time_zone)"
          (t/format "HH:mm:ss.SSS" t)
          (format-offset t)))

(defmethod sql.qp/inline-value [:mysql OffsetDateTime]
  [_ t]
  (format "convert_tz('%s', '%s', @@session.time_zone)"
          (t/format "yyyy-MM-dd HH:mm:ss.SSS" t)
          (format-offset t)))

(defmethod sql.qp/inline-value [:mysql ZonedDateTime]
  [_ t]
  (format "convert_tz('%s', '%s', @@session.time_zone)"
          (t/format "yyyy-MM-dd HH:mm:ss.SSS" t)
          (str (t/zone-id t))))

(defmethod driver/upload-type->database-type :mysql
  [_driver upload-type]
  (case upload-type
    :metabase.upload/varchar-255              [[:varchar 255]]
    :metabase.upload/text                     [:text]
    :metabase.upload/int                      [:bigint]
    :metabase.upload/auto-incrementing-int-pk [:bigint :not-null :auto-increment]
    :metabase.upload/float                    [:double]
    :metabase.upload/boolean                  [:boolean]
    :metabase.upload/date                     [:date]
    :metabase.upload/datetime                 [:datetime]
    :metabase.upload/offset-datetime          [:timestamp]))

(defmulti ^:private type->database-type
  "Internal type->database-type multimethod for MySQL that dispatches on type."
  {:arglists '([type])}
  identity)

(defmethod type->database-type :type/TextLike [_] [:text])
(defmethod type->database-type :type/Text [_] [:text])
(defmethod type->database-type :type/Number [_] [:bigint])
(defmethod type->database-type :type/BigInteger [_] [:bigint])
(defmethod type->database-type :type/Integer [_] [:int])
(defmethod type->database-type :type/Float [_] [:double])
(defmethod type->database-type :type/Decimal [_] [:decimal])
(defmethod type->database-type :type/Boolean [_] [:boolean])
(defmethod type->database-type :type/Date [_] [:date])
(defmethod type->database-type :type/DateTime [_] [:datetime])
(defmethod type->database-type :type/DateTimeWithTZ [_] [:timestamp])
(defmethod type->database-type :type/Time [_] [:time])
(defmethod type->database-type :type/JSON [_] [:json])
(defmethod type->database-type :type/SerializedJSON [_] [:json])

(defmethod driver/type->database-type :mysql
  [_driver base-type]
  (type->database-type base-type))

(defmethod driver/allowed-promotions :mysql
  [_driver]
  {:metabase.upload/int     #{:metabase.upload/float}
   :metabase.upload/boolean #{:metabase.upload/int
                              :metabase.upload/float}})

(defmethod driver/create-auto-pk-with-append-csv? :mysql [_driver] true)

(defmethod driver/table-name-length-limit :mysql
  [_driver]
  ;; https://dev.mysql.com/doc/refman/8.0/en/identifier-length.html
  64)

(defn- format-load
  [_clause [file-path table-name]]
  [(format "LOAD DATA LOCAL INFILE '%s' INTO TABLE %s" file-path (sql/format-entity table-name))])

(sql/register-clause! ::load format-load :insert-into)

(defn- offset-datetime->unoffset-datetime
  "Remove the offset from a datetime, returning a string representation in whatever timezone the `database` is
  configured to use. This is necessary since MariaDB doesn't support timestamp-with-time-zone literals and so we need
  to calculate one by hand."
  [driver database ^OffsetDateTime offset-time]
  (let [zone-id (t/zone-id (driver/db-default-timezone driver database))]
    (t/local-date-time offset-time zone-id)))

(defmulti ^:private value->string
  "Convert a value into a string that's safe for insertion into `database`."
  {:arglists '([driver database val])}
  (fn [_ _ val] (type val)))

(defmethod value->string :default
  [_driver _database val]
  (str val))

(defmethod value->string nil
  [_driver _database _val]
  nil)

(defmethod value->string Boolean
  [_driver _database val]
  (if val
    "1"
    "0"))

(defmethod value->string LocalDateTime
  [_driver _database val]
  (t/format :iso-local-date-time val))

(let [zulu-fmt         "yyyy-MM-dd'T'HH:mm:ss"
      offset-fmt       "XXX"
      zulu-formatter   (DateTimeFormatter/ofPattern zulu-fmt)
      offset-formatter (DateTimeFormatter/ofPattern (str zulu-fmt offset-fmt))]
  (defmethod value->string OffsetDateTime
    [driver database ^OffsetDateTime val]
    (if (mariadb? database)
      (offset-datetime->unoffset-datetime driver database val)
      (t/format (if (.equals (.getOffset val) ZoneOffset/UTC)
                  zulu-formatter
                  offset-formatter)
                val))))

(defn- sanitize-value
  ;; Per https://dev.mysql.com/doc/refman/8.0/en/load-data.html#load-data-field-line-handling
  ;; Backslash is the MySQL escape character within strings in SQL statements. Thus, to specify a literal backslash,
  ;; you must specify two backslashes for the value to be interpreted as a single backslash. The escape sequences
  ;; '\t' and '\n' specify tab and newline characters, respectively.
  [v]
  (if (nil? v)
    "\\N"
    (str/replace v #"\\|\n|\r|\t" {"\\" "\\\\"
                                   "\n" "\\n"
                                   "\r" "\\r"
                                   "\t" "\\t"})))

(defn- row->tsv
  [driver database column-count row]
  (when (not= column-count (count row))
    (throw (Exception. (format "ERROR: missing data in row \"%s\"" (str/join "," row)))))
  (->> row
       (map (comp sanitize-value (partial value->string driver database)))
       (str/join "\t")))

(defn- get-global-variable
  "The value of the given global variable in the DB. Does not do any type coercion, so, e.g., booleans come back as
  \"ON\" and \"OFF\"."
  [db-id var-name]
  (:value
   (first
    (jdbc/query (sql-jdbc.conn/db->pooled-connection-spec (driver.u/lib-database db-id))
                ["show global variables like ?" var-name]))))

(defmethod driver/insert-into! :mysql
  [driver db-id ^String table-name column-names values]
  ;; `local_infile` must be turned on per
  ;; https://dev.mysql.com/doc/refman/8.0/en/load-data.html#load-data-local
  (if (not= (get-global-variable db-id "local_infile") "ON")
    ;; If it isn't turned on, fall back to the generic "INSERT INTO ..." way
    ((get-method driver/insert-into! :sql-jdbc) driver db-id table-name column-names values)
    (let [temp-file (File/createTempFile (name table-name) ".tsv")
          file-path (.getAbsolutePath temp-file)]
      (try
        (let [database (driver.u/lib-database db-id)
              tsvs     (map (partial row->tsv driver database (count column-names)) values)
              dialect (sql.qp/quote-style driver)
              sql     (sql/format {::load   [file-path (keyword table-name)]
                                   :columns (quote-columns driver column-names)}
                                  :quoted true
                                  :dialect dialect)]
          (with-open [^java.io.Writer writer (jio/writer file-path)]
            (doseq [value (interpose \newline tsvs)]
              (.write writer (str value))))
          ;; Bulk-loading needs a connection that will service `LOAD DATA LOCAL INFILE`, which the pooled connections
          ;; refuse (see [[set-local-infile]]), so open a dedicated unpooled one for this statement. That is safe here
          ;; where it is not for user-supplied SQL: the driver only sends the server the file named in the statement,
          ;; and this statement names the temp file we just wrote.
          (driver-api/with-metadata-provider db-id
            (let [details (driver.conn/effective-details (driver-api/database (driver-api/metadata-provider)))]
              (sql-jdbc.conn/with-connection-spec-for-testing-connection [spec [driver details]]
                (jdbc/execute! (set-local-infile spec true) sql)))))
        (finally
          (.delete temp-file))))))

(defmethod driver/insert-col->val [:mysql :jsonl-file]
  [_driver _ column-def v]
  (if (string? v)
    (cond
      (isa? (:type column-def) :type/DateTimeWithTZ)
      (t/offset-date-time v)

      (isa? (:type column-def) :type/DateTime)
      (u.date/parse v)

      :else
      v)
    v))

(defn- parse-grant
  "Parses the contents of a row from the output of a `SHOW GRANTS` statement, to extract the data needed
   to reconstruct the set of table privileges that the current user has. Returns nil if the grant doesn't
   contain any information we care about. Running `help show grants` in the mysql console shows the
   syntax for the output strings of `SHOW GRANTS` statements.

   There are two types of grants we care about: privileges and roles.

   Privilege example:
   (parse-grant \"GRANT SELECT, INSERT, UPDATE, DELETE ON `test-data`.* TO 'metabase'@'localhost'\")
   =>
   {:type            :privileges
    :privilege-types #{:select :insert :update :delete}
    :level           :table
    :object          \"test-data\"}

   Role example:
   (parse-grant \"GRANT 'example_role_1'@'%','example_role_2'@'%' TO 'metabase'@'localhost'\")
   =>
   {:type  :roles
    :roles #{'example_role_1'@'%' 'example_role_2'@'%'}}"
  [grant]
  (condp re-find grant
    #"^GRANT PROXY ON "
    nil
    ;; Under `partial_revokes`, `SHOW GRANTS` emits `REVOKE ... ON ... FROM ...` lines. We ignore them and rely on the
    ;; GRANT lines alone, which yields an optimistic view of privileges (a table revoked from may still look writable).
    ;; In that case the edit fails at runtime rather than every table being treated as uneditable.
    #"^REVOKE "
    nil
    #"^GRANT (.+) ON FUNCTION "
    nil
    #"^GRANT (.+) ON PROCEDURE "
    nil
    ;; GRANT
    ;;     priv_type [(column_list)]
    ;;       [, priv_type [(column_list)]] ...
    ;;     ON object
    ;;     TO user etc.
    ;; }
    ;; For now we ignore column-level privileges. But this is how we could get them in the future.
    #"^GRANT (.+) ON (.+) TO "
    :>>
    (fn [[_ priv-types object]]
      (when-let [priv-types' (if (= priv-types "ALL PRIVILEGES")
                               #{:select :update :delete :insert}
                               (let [split-priv-types (->> (str/split priv-types #", ")
                                                           (map (comp keyword u/lower-case-en))
                                                           set)]
                                 (set/intersection #{:select :update :delete :insert} split-priv-types)))]
        {:type             :privileges
         :privilege-types  (not-empty priv-types')
         :level            (cond
                             (= object "*.*")             :global
                             (str/ends-with? object ".*") :database
                             :else                        :table)
         :object           object}))
    ;; GRANT role [, role] ... TO user etc.
    #"^GRANT (.+) TO "
    :>>
    (fn [[_ roles]]
      ;; role names are case-sensitive to MySQL, so they must be passed back to `SHOW GRANTS ... USING` verbatim
      {:type  :roles
       :roles (set (str/split roles #","))})))

(defn- privilege-grants-for-user
  "Returns a list of parsed privilege grants for a user, taking into account the roles that the user has.
   It does so by first querying: `SHOW GRANTS FOR <user>`. If the results include any roles granted to the user,
   we query `SHOW GRANTS FOR <user> USING <role1> [,<role2>] ...`. The results from this query will contain
   all privileges granted for the user, either directly or indirectly through the role hierarchy."
  [conn-spec user]
  (let [query  (fn [q] (->> (jdbc/query conn-spec q {:as-arrays? true})
                            (drop 1)
                            (map first)))
        grants (map parse-grant (query (str "SHOW GRANTS FOR " user)))
        {role-grants      :roles
         privilege-grants :privileges} (group-by :type grants)]
    (if (seq role-grants)
      (let [roles  (:roles (first role-grants))
            grants (map parse-grant (query (str "SHOW GRANTS FOR " user " USING " (str/join "," roles))))
            {privilege-grants :privileges} (group-by :type grants)]
        privilege-grants)
      privilege-grants)))

(mu/defn- database-grant-matches? :- :boolean
  "Whether a database grant object such as `` `test\\_db%`.* `` matches a database name, with MySQL's `%` and `_` wildcards."
  [object        :- :string
   database-name :- :string]
  (boolean
   (when-let [[_ name-pattern] (re-matches #"`(.+)`\.\*" object)]
     (re-matches (re-pattern (str/join (map (fn [token]
                                              (case token
                                                "%" ".*"
                                                "_" "."
                                                (Pattern/quote (str/replace token #"^\\" ""))))
                                            (re-seq #"\\.|%|_|[^\\%_]+" name-pattern))))
                 database-name))))

(defn- table-names->privileges
  "Given a set of parsed grants for a user, a database name, and a list of table names in the database,
   return a map with table names as keys, and the set of privilege types that the user has on the table as values.

   The rules are:
   - global grants apply to all tables
   - database grants apply to all tables in the databases their name pattern matches
   - table grants apply to the table"
  [privilege-grants database-name table-names]
  (let [{global-grants   :global
         database-grants :database
         table-grants    :table} (group-by :level privilege-grants)
        lower-database-name  (u/lower-case-en database-name)
        all-table-privileges (set/union (:privilege-types (first global-grants))
                                        (into #{}
                                              (comp (filter #(database-grant-matches? (:object %) lower-database-name))
                                                    (mapcat :privilege-types))
                                              database-grants))
        table-privileges (into {}
                               (keep (fn [grant]
                                       (when-let [match (re-find (re-pattern (str "^`" lower-database-name "`.`(.+)`")) (:object grant))]
                                         (let [[_ table-name] match]
                                           [table-name (:privilege-types grant)]))))
                               table-grants)]
    (into {}
          (keep (fn [table-name]
                  (when-let [privileges (not-empty (set/union all-table-privileges (get table-privileges table-name)))]
                    [table-name privileges])))
          table-names)))

;; Coerces boolean fields since mysql returns them as 0/1 integers
(defmethod sql-jdbc.sync/describe-fields-pre-process-xf :mysql
  [_driver _db & _args]
  (map (fn [col]
         (-> col
             (update :pk? pos?)
             (update :database-required pos?)
             (update :database-is-auto-increment pos?)
             (update :database-is-nullable pos?)
             (update :database-is-generated pos?)))))

(defmethod sql-jdbc.sync/describe-fields-sql :mysql
  [driver & {:keys [table-names details]}]
  (sql/format {:select [[:c.column_name :name]
                        [[:- :c.ordinal_position 1] :database-position]
                        [nil :table-schema]
                        [:c.table_name :table-name]
                        (if (some-> details :additional-options (str/includes? "tinyInt1isBit=false"))
                          [[:upper :c.data_type] :database-type]
                          [[:if [:= :column_type [:inline "tinyint(1)"]] [:inline "BIT"] [:upper :c.data_type]] :database-type])
                        [[:= :c.extra [:inline "auto_increment"]] :database-is-auto-increment]
                        [[:and
                          [:or [:= :column_default nil] [:= [:lower :column_default] [:inline "null"]]]
                          [:= :is_nullable [:inline "NO"]]
                          [:not [:= :c.extra [:inline "auto_increment"]]]]
                         :database-required]
                        [[:= :c.column_key [:inline "PRI"]] :pk?]
                        [[:= :is_nullable [:inline "YES"]] :database-is-nullable]
                        [[:if [:= [:lower :column_default] [:inline "null"]] nil :column_default] :database-default]
                        [[:and
                          ;; mariadb
                          [:!= :generation_expression nil]
                          ;; mysql
                          [:<> :generation_expression ""]]
                         :database-is-generated]
                        [[:nullif :c.column_comment [:inline ""]] :field-comment]]
               :from [[:information_schema.columns :c]]
               :where
               [:and [:raw "c.table_schema not in ('information_schema','performance_schema','sys','mysql')"]
                [:raw "c.table_name not in ('innodb_table_stats', 'innodb_index_stats')"]
                (when-let [db-name ((some-fn :db :dbname) details)]
                  [:= :c.table_schema db-name])
                (when (seq table-names) [:in [:lower :c.table_name] (map u/lower-case-en table-names)])]
               :order-by [:c.table_name :c.ordinal_position]}
              :dialect (sql.qp/quote-style driver)))

(defmethod sql-jdbc.sync/describe-fks-sql :mysql
  [driver & {:keys [table-names]}]
  (sql/format {:select [[nil :pk-table-schema]
                        [:a.referenced_table_name :pk-table-name]
                        [:a.referenced_column_name :pk-column-name]
                        [nil :fk-table-schema]
                        [:a.table_name :fk-table-name]
                        [:a.column_name :fk-column-name]]
               :from [[:information_schema.key_column_usage :a]]
               :join [[:information_schema.table_constraints :b] [:using :constraint_schema :constraint_name :table_name]]
               :where [:and [:= :b.constraint_type [:inline "FOREIGN KEY"]]
                       [:!= :a.referenced_table_schema nil]
                       (when (seq table-names) [:in :a.table_name table-names])]
               :order-by [:a.table_name]}
              :dialect (sql.qp/quote-style driver)))

(def ^:private ^:const mariadb-json-table-field-error-code 4176)

(defmethod sql-jdbc.execute/impl-error-in-query? :mysql
  [driver ^SQLException e]
  (or ((get-method sql-jdbc.execute/impl-error-in-query? :sql-jdbc) driver e)
      (and (= "HY000" (.getSQLState e))
           (= mariadb-json-table-field-error-code (.getErrorCode e)))))

(defmethod sql-jdbc/impl-query-canceled? :mysql [_ ^SQLException e]
  ;; ok to hardcode driver name here because this function only supports app DB types
  (driver-api/query-canceled-exception? :mysql e))

(defmethod sql-jdbc/drop-index-sql :mysql [_ _schema table-name index-name]
  (let [{quote-identifier :quote} (sql/get-dialect :mysql)]
    (format "DROP INDEX %s ON %s" (quote-identifier (name index-name)) (quote-identifier (name table-name)))))

;;; ------------------------------------------------- User Impersonation --------------------------------------------------

(defmethod driver.sql/default-database-role :mysql
  [_driver database]
  (-> database driver.conn/effective-details :role))

(def ^{:arglists '([conn s])} memoized-quote-string-literal
  "Call quotename(?, '''') on MySQL to quote a string literal, and escape any embedded single quotes, for use
  with [[sql-jdbc/set-role-statement]] below; presumably this should never change so use a bounded cache to avoid the
  overhead of calling this on every query."
  (memoize/bounded
   (-> (fn [conn s]
         (:s (next.jdbc/execute-one! conn ["SELECT quote(?) AS s;" s])))
       (vary-meta assoc :clojure.core.memoize/args-fn (fn [[_conn s]] s)))))

(defn- quote-role
  "MySQL allows roles like `webapp@localhost`, and the correct way to quote that is `'webapp'@'localhost'."
  [conn role]
  (let [parts       (->> (str/split role #"@" 2)
                         (map (partial memoized-quote-string-literal conn)))]
    (if (= (count parts) 2)
      (str (first parts) \@ (second parts))
      (first parts))))

(defmethod sql-jdbc/set-role-statement :mysql
  [_driver conn role]
  (format "SET ROLE %s;" (quote-role conn role)))

(defmethod sql-jdbc/impl-table-known-to-not-exist? :mysql
  [_ e]
  (= (sql-jdbc/get-sql-state e) "42S02"))

(defmethod driver.sql/default-schema :mysql
  [_driver _database]
  nil)

;; Override db-type-name to handle tinyint(1) as boolean
;; During sync, tinyint(1) is mapped to BIT (boolean) unless tinyInt1isBit=false is set
;; We need to do the same during query execution to ensure type consistency
(defmethod sql-jdbc.execute/db-type-name :mysql
  [_driver ^ResultSetMetaData rsmeta column-index]
  (let [db (try
             (driver-api/database (driver-api/metadata-provider))
             (catch Throwable _ nil))
        tiny-int-1-is-bit? (not (some-> db driver.conn/effective-details :additional-options (str/includes? "tinyInt1isBit=false")))
        db-type-name (.getColumnTypeName rsmeta column-index)
        precision    (try
                       (.getPrecision rsmeta column-index)
                       (catch Throwable _ nil))]
    (if (and (= "TINYINT" db-type-name)
             (= precision 1)
             tiny-int-1-is-bit?)
      "BIT"
      db-type-name)))

(defmethod driver/extra-info :mysql
  [_driver]
  nil)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                         Workspace Isolation                                                    |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- quote-schema [s] (sql.u/quote-name :mysql :schema s))
(defn- quote-field  [s] (sql.u/quote-name :mysql :field s))

(defn- grant-db-wildcards?
  "Whether `_` and `%` are wildcards in the database of a `GRANT ... ON db.*`. They are, unless MySQL's
  `partial_revokes` is ON, which makes them literal. MariaDB has no `partial_revokes`."
  [conn]
  (not= "ON" (:value (first (jdbc/query conn ["SHOW GLOBAL VARIABLES LIKE 'partial_revokes'"])))))

(defn- quote-grant-db
  "`db` quoted as the database of a `GRANT ... ON db.*`. When `_` and `%` are wildcards there, a grant on `mb_ws`
  would also cover `mbXws`: they are escaped, so the grant covers `db` alone. `\\` is the escape character there,
  so it is escaped too."
  [wildcards? db]
  (quote-schema (cond-> db
                  wildcards? (str/replace #"[\\\\_%]" "\\\\$0"))))

(defn- mysql-user-exists?
  "Check if a MySQL user exists."
  [conn username]
  (seq (jdbc/query conn ["SELECT 1 FROM mysql.user WHERE user = ?" username])))

(defn- database-exists? [conn db-name]
  (seq (jdbc/query conn ["SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?" db-name])))

(defn- workspace-object-exists-error [kind quoted-name]
  (ex-info (format "The warehouse already has a %s named %s. It may belong to another workspace, so it was left unchanged."
                   kind quoted-name)
           {:status-code 409, :workspace/cleanup? false}))

(defn- init-workspace-isolation-sqls
  "The three statements that create the workspace database `db-name`, create the user `user` with the password
  `escaped-password`, and grant the user DML and DDL privileges on that database. `escaped-password` must already be
  escaped for a SQL string literal. `wildcards?` says whether `_` and `%` are wildcards in the database name of the
  GRANT. No statement uses IF NOT EXISTS: an object that is already there may belong to another workspace."
  [wildcards? db-name user escaped-password]
  (let [quoted-user (quote-field user)]
    [(format "CREATE DATABASE %s" (quote-schema db-name))
     (format "CREATE USER %s@'%%' IDENTIFIED BY '%s'" quoted-user escaped-password)
     ;; Least-privilege grant on the workspace's own DB (vs. ALL PRIVILEGES,
     ;; dropping GRANT OPTION, CREATE VIEW/ROUTINE, TRIGGER, etc.):
     ;;   SELECT, INSERT, UPDATE, DELETE - full DML on its own tables
     ;;   CREATE - transform target / CTAS
     ;;   DROP   - swap/cleanup
     ;;   ALTER  - required (with DROP/CREATE) for RENAME TABLE swaps
     (format "GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, DROP, ALTER ON %s.* TO %s@'%%'"
             (quote-grant-db wildcards? db-name) quoted-user)]))

(defn- execute-init-sql!
  "Runs the init statement `sql`. A server error whose code is a key of `refusals` means that another session created
  the object after the existence check: the error becomes the refusal that the code's function returns. Any other
  error is rethrown with `secrets` scrubbed from it."
  [^Statement stmt ^String sql secrets refusals]
  (try
    (.execute stmt sql)
    (catch java.sql.SQLException e
      (if-let [refusal (get refusals (.getErrorCode e))]
        (throw (refusal))
        (throw (driver.u/scrub-exceptions e secrets))))))

(defn- drop-created-database!
  "Drops the database `db-name` that this init has just created, before it refuses a user that another session
  created. When the drop fails, the refusal still stands, so that provisioning does not run teardown on the other
  session's user: the database is left behind, with a warning."
  [^Statement stmt db-name]
  (try
    (.execute stmt (format "DROP DATABASE %s" (quote-schema db-name)))
    (catch java.sql.SQLException e
      (log/warnf "Cannot drop workspace database %s after a user of the same workspace appeared: %s"
                 db-name (ex-message e)))))

(defn- kill-privileges
  "The global privileges that each let a login end another user's session on the server `metadata` describes. The
  first one is the one to grant. MySQL accepts CONNECTION_ADMIN or the deprecated SUPER. MariaDB has CONNECTION ADMIN
  from 10.5, and from 11.0 SUPER no longer includes it."
  [^DatabaseMetaData metadata]
  (let [version [(.getDatabaseMajorVersion metadata) (.getDatabaseMinorVersion metadata)]]
    (cond
      (not= "MariaDB" (.getDatabaseProductName metadata)) ["CONNECTION_ADMIN" "SUPER"]
      (neg? (compare version [10 5]))                     ["SUPER"]
      (neg? (compare version [11 0]))                     ["CONNECTION ADMIN" "SUPER"]
      :else                                               ["CONNECTION ADMIN"])))

(defn- global-privileges
  "The privileges that `grants`, the lines of `SHOW GRANTS`, grant on `*.*`."
  [grants]
  (into #{}
        (comp (keep #(second (re-find #"^GRANT ([^`]+?) ON \*\.\* TO " %)))
              (mapcat #(str/split % #","))
              (map str/trim))
        grants))

(defn- missing-session-privileges
  "The privileges to grant a login with the global `privileges` so that it can see other users' sessions (PROCESS) and
  end them (one of `kill-privileges`). Empty when it has them."
  [privileges kill-privileges]
  (if (contains? privileges "ALL PRIVILEGES")
    []
    (cond-> []
      (not (contains? privileges "PROCESS")) (conj "PROCESS")
      (not-any? privileges kill-privileges)  (conj (first kill-privileges)))))

(defn- quote-account
  "`account`, a `user@host` as `CURRENT_USER()` returns it, quoted for a GRANT."
  [account]
  (let [at (str/last-index-of account "@")]
    (str (quote-field (subs account 0 at)) "@" (quote-field (subs account (inc at))))))

(defn- check-admin-can-end-sessions!
  "Throws a 412 unless the admin connection's login can see and end other users' sessions: teardown ends the workspace
  user's sessions, which otherwise keep their access to the bound database after DROP USER. `SHOW GRANTS` without FOR
  lists the grants of the login and of its active roles, including the roles those roles hold, so a privilege held
  through a role counts. When the lines cannot be read, the check finds no privilege and refuses."
  [^Connection conn]
  (let [grants  (map (comp first vals) (jdbc/query {:connection conn} ["SHOW GRANTS"]))
        missing (missing-session-privileges (global-privileges grants) (kill-privileges (.getMetaData conn)))]
    (when (seq missing)
      (let [login (quote-account (:login (first (jdbc/query {:connection conn} ["SELECT CURRENT_USER() AS login"]))))]
        (throw (ex-info (format (str "The admin connection's login %s lacks %s, which it needs to see and end the workspace "
                                     "user's sessions when it removes the workspace. Have an administrator run "
                                     "`GRANT %s ON *.* TO %s;` and retry.")
                                login (str/join " and " missing) (str/join ", " missing) login)
                        {:status-code 412, :workspace/cleanup? false}))))))

(defn- public-role-supported?
  "Whether the server has MariaDB's PUBLIC role, which every login holds: MariaDB has it from 10.11, MySQL never."
  [^DatabaseMetaData metadata]
  (and (= "MariaDB" (.getDatabaseProductName metadata))
       (>= (compare [(.getDatabaseMajorVersion metadata) (.getDatabaseMinorVersion metadata)] [10 11]) 0)))

(defn- public-revoke-sql
  "The statement that revokes the grant on the line `grant` of `SHOW GRANTS FOR PUBLIC`, or nil when the grantee of
  the line is not PUBLIC, as on the lines that list the grants of a role granted to PUBLIC."
  [grant]
  (when-let [[_ privileges] (re-matches #"^GRANT (.+) TO PUBLIC.*$" grant)]
    (str "REVOKE " privileges " FROM PUBLIC;")))

(defn- check-no-roles-for-every-login!
  "Throws a 412 when the server gives every login, the workspace user included, the privileges of some role: a role
  named in MySQL's `mandatory_roles`, which a login can activate with SET ROLE even when it is not active at login, or
  a grant to MariaDB's PUBLIC role. Through them the workspace user could reach beyond its own database. Any such role
  counts, whatever it grants. `mandatory_roles` does not exist on MariaDB, and the PUBLIC role exists only from
  MariaDB 10.11; any login can read both."
  [^Connection conn]
  (let [mandatory (:value (first (jdbc/query {:connection conn} ["SHOW GLOBAL VARIABLES LIKE 'mandatory_roles'"])))]
    (when-not (str/blank? mandatory)
      (throw (ex-info (format (str "The warehouse's `mandatory_roles` setting names %s, which every login holds, so a "
                                   "workspace user could use their privileges outside its own database. Have an "
                                   "administrator run `SET PERSIST mandatory_roles = '';` and retry.")
                              mandatory)
                      {:status-code 412, :workspace/cleanup? false}))))
  (when (public-role-supported? (.getMetaData conn))
    (when-let [grants (seq (map (comp first vals) (jdbc/query {:connection conn} ["SHOW GRANTS FOR PUBLIC"])))]
      (throw (ex-info (format (str "The warehouse grants privileges to PUBLIC, which every login holds, so a workspace "
                                   "user could use them outside its own database. Have an administrator run `%s` and "
                                   "retry.")
                              (str/join " " (keep public-revoke-sql grants)))
                      {:status-code 412, :workspace/cleanup? false})))))

(defn- account-lock-supported?
  "Whether the server has `ACCOUNT LOCK`. MySQL has it in every supported version, and MariaDB has it from 10.4."
  [^DatabaseMetaData metadata]
  ;; not `db-version`: it parses the version as a double, and the double 10.11 is less than 10.4
  (or (not= "MariaDB" (.getDatabaseProductName metadata))
      (>= (compare [(.getDatabaseMajorVersion metadata) (.getDatabaseMinorVersion metadata)] [10 4]) 0)))

(defn- check-account-lock-supported!
  "Throws a 412 on MariaDB before 10.4, which has no ACCOUNT LOCK: without it a workspace user can open a session between
  the kills and the drops of teardown, and that session keeps reading the bound database."
  [^DatabaseMetaData metadata]
  (when-not (account-lock-supported? metadata)
    (throw (ex-info (format (str "The warehouse runs MariaDB %d.%d. Workspaces need MariaDB 10.4 or later, because "
                                 "earlier versions cannot lock the workspace user's login during teardown.")
                            (.getDatabaseMajorVersion metadata) (.getDatabaseMinorVersion metadata))
                    {:status-code 412, :workspace/cleanup? false}))))

(defmethod driver/init-workspace-isolation! :mysql
  [driver database workspace]
  ;; MySQL doesn't have schemas in the PostgreSQL sense - each database is its own namespace.
  ;; We create a separate database for workspace isolation.
  (let [db-name          (:schema workspace)
        {:keys [user password]} (:database_details workspace)
        escaped-password (sql.u/escape-sql password :ansi)]
    ;; No transaction: MySQL DDL (CREATE DATABASE/USER, GRANT) implicitly commits
    ;; per statement, so a transaction wrapper would be decorative. Failure
    ;; recovery is compensation via the idempotent destroy, not rollback.
    (sql-jdbc.execute/do-with-connection-with-options
     driver (driver.u/ensure-lib-database database) {:write? true}
     (fn [^Connection conn]
       ;; refused before any DDL, so the refusal leaves nothing to tear down
       (check-account-lock-supported! (.getMetaData conn))
       (check-admin-can-end-sessions! conn)
       (check-no-roles-for-every-login! conn)
       (when (mysql-user-exists? {:connection conn} user)
         (throw (workspace-object-exists-error "user" (quote-field user))))
       (when (database-exists? {:connection conn} db-name)
         (throw (workspace-object-exists-error "database" (quote-schema db-name))))
       ;; One statement at a time, not a batch: the connector runs the rest of a batch after a failed statement, so
       ;; a CREATE that fails on another session's object would still reach the GRANT.
       (with-open [^Statement stmt (.createStatement conn)]
         (let [[create-database create-user grant] (init-workspace-isolation-sqls (grant-db-wildcards? {:connection conn})
                                                                                  db-name user escaped-password)
               secrets [password escaped-password]]
           ;; 1007 ER_DB_CREATE_EXISTS and 1396 ER_CANNOT_USER: another session created the object after the check
           (execute-init-sql! stmt create-database secrets
                              {1007 #(workspace-object-exists-error "database" (quote-schema db-name))})
           (execute-init-sql! stmt create-user secrets
                              {1396 (fn []
                                      (drop-created-database! stmt db-name)
                                      (workspace-object-exists-error "user" (quote-field user)))})
           (execute-init-sql! stmt grant secrets {})))))
    nil))

(defn- lock-workspace-user-sql
  "The statement that locks the account of the workspace user `user`, so that the user cannot open a session between
  the kills and the drops of teardown."
  [user]
  (format "ALTER USER IF EXISTS %s@'%%' ACCOUNT LOCK" (quote-field user)))

(defn- drop-workspace-isolation-sqls [db-name user user-exists?]
  (cond-> [(format "DROP DATABASE IF EXISTS %s" (quote-schema db-name))]
    user-exists? (conj (format "DROP USER IF EXISTS %s@'%%'" (quote-field user)))))

(def ^:private workspace-lock-wait-timeout
  "The most seconds a teardown statement waits for a lock that another session holds, such as a session of a user other
  than the workspace user on one of the workspace's tables. A lower `lock_wait_timeout` of the connection stays."
  30)

(defn- kill-user-sessions!
  "Ends each session of `user` that the admin login can see (it needs PROCESS) and may end (it needs one of
  [[kill-privileges]]). Init refuses an admin login without these privileges. When the login has lost one since init,
  a session it cannot see stays open, and a KILL it may not run is logged and skipped; either session keeps its access
  until it disconnects. Init also refuses MariaDB before 10.4, which has no ACCOUNT LOCK; there, the user can open a new
  session after the kills. A session open in a transaction holds metadata locks on the tables it used, and DROP DATABASE waits for them,
  for at most [[workspace-lock-wait-timeout]] seconds; DROP USER leaves its sessions open."
  [conn ^Statement stmt user]
  (doseq [id (map :id (jdbc/query conn ["SELECT ID AS id FROM information_schema.PROCESSLIST WHERE USER = ?" user]))]
    (try
      (.execute stmt (format "KILL %d" (long id)))
      (catch java.sql.SQLException e
        (case (.getErrorCode e)
          ;; ER_NO_SUCH_THREAD: the session ended on its own
          1094 nil
          ;; ER_KILL_DENIED_ERROR: the admin lacks the kill privilege. The drops still succeed while the session is
          ;; idle; DROP DATABASE waits only if it holds a metadata lock.
          1095 (log/warnf (str "Cannot end session %d of workspace user %s: the admin connection's login lacks %s. The "
                               "session keeps its access until it disconnects, and teardown may wait for its locks: %s")
                          (long id) user
                          (str/join " or " (kill-privileges (.getMetaData ^Connection (jdbc/db-connection conn))))
                          (ex-message e))
          (throw e))))))

(defmethod driver/destroy-workspace-isolation! :mysql
  [driver database workspace]
  (let [db-name  (:schema workspace)
        username (-> workspace :database_details :user)]
    (sql-jdbc.execute/do-with-connection-with-options
     driver (driver.u/ensure-lib-database database) {:write? true}
     (fn [^Connection conn]
       (let [user-exists? (boolean (mysql-user-exists? {:connection conn} username))]
         (with-open [^Statement stmt (.createStatement conn)]
           (when (and user-exists? (account-lock-supported? (.getMetaData conn)))
             (.execute stmt (lock-workspace-user-sql username)))
           ;; also when the user is gone: its sessions outlive DROP USER, and hold the locks DROP DATABASE waits for
           (kill-user-sessions! {:connection conn} stmt username)
           ;; The drops wait for a lock at most [[workspace-lock-wait-timeout]] seconds. The connection returns to the
           ;; pool, so its own timeout is restored afterwards.
           (let [previous (:t (first (jdbc/query {:connection conn} ["SELECT @@SESSION.lock_wait_timeout AS t"])))]
             (.execute stmt (format "SET SESSION lock_wait_timeout = %d"
                                    (min (long previous) workspace-lock-wait-timeout)))
             (try
               ;; One statement at a time, not a batch: the connector runs DROP USER after a failed DROP DATABASE, and a
               ;; retry would then find no user while the database stays.
               (doseq [sql (drop-workspace-isolation-sqls db-name username user-exists?)]
                 (try
                   (.execute stmt ^String sql)
                   (catch java.sql.SQLException e
                     ;; ER_LOCK_WAIT_TIMEOUT
                     (if (= 1205 (.getErrorCode e))
                       (throw (ex-info (str "Another session holds a lock that removing this workspace needs, such as a "
                                            "session on one of its tables. Retry once that session ends.")
                                       {:status-code 409} e))
                       (throw e)))))
               (finally
                 (.execute stmt (format "SET SESSION lock_wait_timeout = %d" (long previous))))))))))))

(defn- grant-workspace-read-access-sqls
  "The statements that grant `username` SELECT on all tables in `bound-db`, the database that the Metabase `Database`
  connects to, and in each database named in `schemas`. MySQL has no schema layer, so each entry of `schemas` is a
  database name. `schemas` may be empty. The grant on `bound-db` is always made, because the workspace reads that
  database and the JDBC handshake of the workspace user needs access to it. `wildcards?` says whether `_` and `%`
  are wildcards in the database name of a GRANT."
  [wildcards? username bound-db schemas]
  (let [quoted-user (quote-field username)]
    (mapv (fn [db]
            (format "GRANT SELECT ON %s.* TO %s@'%%'"
                    (quote-grant-db wildcards? db) quoted-user))
          (distinct (cons bound-db schemas)))))

(defmethod driver/grant-workspace-read-access! :mysql
  [driver database workspace schemas]
  ;; Each entry in `schemas` is interpreted as a MySQL database name. The
  ;; workspace SA gets database-wide SELECT via `GRANT SELECT ON db.*`. The
  ;; Metabase `Database` row's `:details.db` is the bound database, but MySQL
  ;; itself allows `GRANT SELECT ON other_db.*` as long as the admin has it,
  ;; so we don't reject inputs that don't equal `:details.db`.
  (let [username (-> workspace :database_details :user)
        bound-db (driver.sql/db-slot-value driver database)]
    (sql-jdbc.execute/do-with-connection-with-options
     driver (driver.u/ensure-lib-database database) {:write? true}
     (fn [^Connection conn]
       (with-open [^Statement stmt (.createStatement conn)]
         (doseq [sql (grant-workspace-read-access-sqls (grant-db-wildcards? {:connection conn})
                                                       username bound-db schemas)]
           (.addBatch ^Statement stmt ^String sql))
         (try
           (.executeBatch ^Statement stmt)
           (catch Throwable t
             (throw (driver.u/batch-exception t)))))))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Indexes (Index Manager)                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmethod driver/supported-index-methods :mysql
  [_driver _database]
  ;; spatial is niche, and InnoDB silently rewrites USING HASH into btree, so neither is offered.
  (let [name+cols [driver.common/index-name-field driver.common/index-columns-field]]
    {:btree    {:lifecycle    :standalone
                :display-name (deferred-tru "B-Tree")
                :fields       [driver.common/index-name-field
                               driver.common/index-unique-field
                               driver.common/index-columns-field]}
     :fulltext {:lifecycle    :standalone
                :display-name (deferred-tru "Full-text")
                :fields       name+cols}}))

(defn- mysql-index-column-sql
  "Quote an indexed column, appending `ASC`/`DESC` only for btree (fulltext has no per-column order)."
  [btree? {col-name :name :keys [direction]}]
  (cond-> (sql.u/quote-name :mysql :field col-name)
    (and btree? direction) (str " " (u/upper-case-en (name direction)))))

(defn- create-index-sql
  [schema table {index-name :name, :keys [kind columns unique]}]
  (let [fulltext? (= kind :fulltext)
        target    (apply sql.u/quote-name :mysql :table (if (not-empty schema) [schema table] [table]))
        cols      (str/join ", " (map #(mysql-index-column-sql (not fulltext?) %) columns))]
    (format "CREATE %sINDEX %s ON %s (%s)"
            (cond fulltext? "FULLTEXT "
                  unique    "UNIQUE "
                  :else     "")
            (sql.u/quote-name :mysql :field index-name)
            target
            cols)))

(defn- utf8-string-expr
  "A MySQL expression evaluating to the string `s`, hex-encoded so there is nothing to escape and SQL injection is
  impossible. Index names are unvalidated free-form user input and `sql.u/escape-sql` is explicitly not safe for that
  (a backslash defeats its quote-doubling, and its escaping is session-dependent), so we use the hex pattern instead.
  Use [[utf8-string-literal]] instead anywhere the result is compared against a column -- this one is `IMPLICIT` and
  would clash with the column's collation."
  [^String s]
  (format "CONVERT(UNHEX('%s') USING utf8mb4)" (codecs/bytes->hex (.getBytes s "UTF-8"))))

(defmethod driver/compile-create-index :mysql
  [_driver schema table {index-name :name, :keys [if-not-exists] :as structured}]
  (let [create (create-index-sql schema table structured)]
    (if-not if-not-exists
      [[create]]
      ;; MySQL has no `CREATE INDEX IF NOT EXISTS`, and the apply path re-issues creates on full rebuilds, so guard
      ;; with dynamic SQL that runs the create only when no index of this name exists. Strings (including the whole
      ;; CREATE statement) are inlined as hex-encoded expressions rather than bound params because the MariaDB driver
      ;; rejects `?` placeholders inside `SET @var := (SELECT ...)`.
      [[(format "SET @mb_idx_exists := (SELECT COUNT(*) FROM information_schema.statistics
                                        WHERE table_schema = %s AND table_name = %s AND index_name = %s)"
                (if (not-empty schema) (utf8-string-expr schema) "DATABASE()")
                (utf8-string-expr table)
                (utf8-string-expr index-name))]
       [(format "SET @mb_idx_sql := IF(@mb_idx_exists > 0, 'DO 0', %s)"
                (utf8-string-expr create))]
       ["PREPARE mb_idx_stmt FROM @mb_idx_sql"]
       ["EXECUTE mb_idx_stmt"]
       ["DEALLOCATE PREPARE mb_idx_stmt"]])))

(defn- mysql-index-type->kind
  [index-type]
  (case (u/upper-case-en (or index-type ""))
    "FULLTEXT" :fulltext
    "SPATIAL"  :spatial
    :btree))

(defn- mysql-index-rows->index
  "Collapse one index's per-column `information_schema.statistics` rows (ordered by `SEQ_IN_INDEX`) into an index map."
  [rows]
  (let [{:keys [index_name non_unique index_type]} (first rows)]
    {:name              index_name
     :kind              (mysql-index-type->kind index_type)
     :access-method     (some-> index_type u/lower-case-en)
     :is-unique         (zero? (long non_unique))
     :is-primary        (= index_name "PRIMARY")
     :is-valid          true
     :key-columns       (mapv :column_name rows)
     :include-columns   []
     :partial-predicate nil
     :definition        nil}))

(defmethod driver/fetch-table-indexes :mysql
  [_driver database schema table]
  (->> (jdbc/query
        (sql-jdbc.conn/db->pooled-connection-spec database)
        ["SELECT index_name, seq_in_index, column_name, non_unique, index_type
          FROM information_schema.statistics
          WHERE table_schema = COALESCE(?, DATABASE()) AND table_name = ?
          ORDER BY index_name, seq_in_index"
         (not-empty schema) table])
       (partition-by :index_name)
       (mapv mysql-index-rows->index)))

(defmethod driver/compile-drop-temp-table :mysql
  [driver table]
  [(first (sql.qp/format-honeysql driver [:raw ["DROP TEMPORARY TABLE IF EXISTS " [:inline (keyword table)]]]))
   []])

(defn merge-mysql-catalog-info
  "Pure helper merging MySQL `information_schema` `tables`, `views`, and `partitions` rows onto `tables`."
  [tables info-table-rows info-view-rows partition-rows]
  (let [tables-by-name (into {}
                             (map (fn [{:keys [table_name table_type table_rows data_length index_length update_time create_time]}]
                                    (let [bytes (when (or (some? data_length) (some? index_length))
                                                  (+ (long (or data_length 0)) (long (or index_length 0))))
                                          ts    (driver.s/->offset-datetime (or update_time create_time))]
                                      [table_name
                                       (cond-> {}
                                         (driver.s/normalize-table-type table_type)
                                         (assoc :table_type (driver.s/normalize-table-type table_type))

                                         (some? bytes)
                                         (assoc :estimated_bytes bytes)

                                         (some? table_rows)
                                         (assoc :estimated_row_count (long table_rows))

                                         ts
                                         (assoc :table_last_altered_at ts))])))
                             info-table-rows)
        views-by-name  (into {}
                             (keep (fn [{:keys [table_name view_definition]}]
                                     (when-not (str/blank? view_definition)
                                       [table_name (str/trim view_definition)])))
                             info-view-rows)
        parts-by-name  (into {}
                             (keep (fn [[table-name rows]]
                                     (let [exprs (->> rows
                                                      (keep :partition_expression)
                                                      (map str/trim)
                                                      (remove str/blank?)
                                                      distinct)]
                                       (when (seq exprs)
                                         [table-name (str/join ", " exprs)]))))
                             (group-by :table_name partition-rows))]
    (mapv (fn [{table-name :name :as table}]
            (let [extra    (get tables-by-name table-name)
                  view-def (get views-by-name table-name)
                  part-by  (get parts-by-name table-name)]
              (cond-> table
                (:table_type extra)               (assoc :table_type (:table_type extra))
                (some? (:estimated_bytes extra))  (assoc :estimated_bytes (:estimated_bytes extra))
                (and (nil? (:estimated_row_count table))
                     (some? (:estimated_row_count extra)))
                (assoc :estimated_row_count (:estimated_row_count extra))
                (:table_last_altered_at extra)    (assoc :table_last_altered_at (:table_last_altered_at extra))
                view-def                          (assoc :view_definition view-def)
                part-by                           (assoc :partition_by part-by))))
          tables)))

(defmethod sql-jdbc.sync.interface/enrich-active-tables :mysql
  [_driver ^Connection conn tables]
  (if (empty? tables)
    tables
    (let [run-q (fn [sql]
                  (try
                    (jdbc/query {:connection conn} [sql])
                    (catch Throwable e
                      (log/debugf e "Could not query MySQL catalog metadata: %s" sql)
                      [])))
          info-tables (run-q (str "SELECT table_name, table_type, table_rows, data_length, index_length,"
                                  " update_time, create_time"
                                  " FROM information_schema.tables"
                                  " WHERE table_schema = DATABASE()"))
          info-views  (run-q (str "SELECT table_name, view_definition"
                                  " FROM information_schema.views"
                                  " WHERE table_schema = DATABASE()"))
          part-rows   (run-q (str "SELECT DISTINCT table_name, partition_expression"
                                  " FROM information_schema.partitions"
                                  " WHERE table_schema = DATABASE() AND partition_expression IS NOT NULL"))]
      (merge-mysql-catalog-info tables info-tables info-views part-rows))))

(defmethod driver/describe-table-constraints :mysql
  [driver database & {:keys [table-names] :as options}]
  (let [jdbc-constraints (vec ((get-method driver/describe-table-constraints :sql-jdbc) driver database options))
        table-allow      (when (some? table-names) (set table-names))
        check-entries    (try
                           (sql-jdbc.execute/do-with-connection-with-options
                            driver database nil
                            (fn [^Connection conn]
                              (->> (jdbc/query
                                    {:connection conn}
                                    [(str "SELECT tc.table_name, tc.constraint_name, tc.enforced, cc.check_clause"
                                          " FROM information_schema.table_constraints tc"
                                          " JOIN information_schema.check_constraints cc"
                                          "   ON cc.constraint_schema = tc.table_schema"
                                          "  AND cc.constraint_name = tc.constraint_name"
                                          " WHERE tc.table_schema = DATABASE()"
                                          "   AND tc.constraint_type = 'CHECK'")])
                                   (keep (fn [{:keys [table_name constraint_name enforced check_clause]}]
                                           (when (and (not (str/blank? table_name))
                                                      (not (str/blank? check_clause))
                                                      (or (nil? table-allow) (contains? table-allow table_name)))
                                             (cond-> {:table-schema    nil
                                                      :table-name      table_name
                                                      :constraint-type "check"
                                                      :columns         []
                                                      :check-clause    (str/trim check_clause)
                                                      :is-enforced     (if (string? enforced)
                                                                         (= "YES" (u/upper-case-en (str/trim enforced)))
                                                                         true)}
                                               (not (str/blank? constraint_name)) (assoc :name constraint_name)))))
                                   vec)))
                           (catch Throwable e
                             (log/debugf e "Could not read MySQL CHECK constraints from information_schema.check_constraints")
                             []))]
    (into jdbc-constraints check-entries)))

(defmethod driver/llm-sql-dialect-resource :mysql [_]
  "metabot/prompts/dialects/mysql.md")

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                     Stage 1B Zero-Data-Scan Engine Internals                                   |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn parse-mysql-enum-or-set-values
  "Parse MySQL `information_schema.columns.column_type` `enum('a','b','it''s')` or `set(...)` specifications into an
  ordered vector of unescaped string literals, or `nil` when `column-type` is not an `enum`/`set`."
  [column-type]
  (when (string? column-type)
    (when-let [[_ inner] (re-matches #"(?is)\s*(?:enum|set)\s*\((.*)\)\s*(?:character\s+set.*)?$" column-type)]
      (let [vals (->> (re-seq #"'(?:''|\\'|\\\\|[^'])*'" inner)
                      (clojure.core/mapv (fn [lit]
                                           (-> (subs lit 1 (dec (count lit)))
                                               (str/replace "''" "'")
                                               (str/replace "\\'" "'")
                                               (str/replace "\\\\" "\\")))))]
        (when (seq vals) vals)))))

(defn- decode-mysql-histogram-scalar
  [v]
  (if (and (string? v) (str/starts-with? v "base64:type"))
    (if-let [[_ b64] (re-matches #"^base64:type\d+:(.*)$" v)]
      (try
        (String. (.decode (Base64/getDecoder) ^String b64) StandardCharsets/UTF_8)
        (catch Throwable _ v))
      v)
    v))

(defn parse-mysql-histogram-json
  "Parse a MySQL 8 `information_schema.column_statistics.histogram` JSON object (`singleton` or `equi-height`) into
  Stage 1B column-stats keys (`:null-fraction`, `:distinct-count-estimate`, `:most-common-values`, `:min-value`,
  `:max-value`, `:histogram-bounds`)."
  [raw-json]
  (when-let [hist (cond
                    (map? raw-json) raw-json
                    (and (string? raw-json) (not (str/blank? raw-json)))
                    (try (json/decode+kw raw-json) (catch Throwable _ nil))
                    :else nil)]
    (let [htype   (:histogram-type hist)
          null-f  (:null-values hist)
          buckets (:buckets hist)]
      (cond
        (= "singleton" htype)
        (let [[mcvs _] (reduce (fn [[acc prev-cum] bucket]
                                 (if (and (sequential? bucket) (>= (count bucket) 2))
                                   (let [val  (decode-mysql-histogram-scalar (nth bucket 0))
                                         cum  (double (nth bucket 1))
                                         freq (max 0.0 (- cum prev-cum))]
                                     [(conj acc {:value val, :frequency freq}) cum])
                                   [acc prev-cum]))
                               [[] 0.0]
                               buckets)
              vals-vec (clojure.core/mapv :value mcvs)]
          (cond-> {}
            (number? null-f) (assoc :null-fraction (double null-f))
            (seq mcvs)       (assoc :distinct-count-estimate (double (count mcvs))
                                    :most-common-values (vec (sort-by #(- (:frequency %)) mcvs))
                                    :min-value (first vals-vec)
                                    :max-value (peek vals-vec))))

        (= "equi-height" htype)
        (let [valid-b (filterv #(and (sequential? %) (>= (count %) 4)) buckets)
              ndv     (reduce + 0.0 (map #(double (nth % 3)) valid-b))
              bounds  (when (seq valid-b)
                        (into [(decode-mysql-histogram-scalar (nth (first valid-b) 0))]
                              (map #(decode-mysql-histogram-scalar (nth % 1)))
                              valid-b))]
          (cond-> {}
            (number? null-f) (assoc :null-fraction (double null-f))
            (pos? ndv)       (assoc :distinct-count-estimate ndv)
            (seq bounds)     (assoc :min-value (first bounds)
                                    :max-value (peek bounds)
                                    :histogram-bounds bounds)))

        (number? null-f)
        {:null-fraction (double null-f)}

        :else nil))))

(defn mysql-column-stats-rows->entries
  "Pure helper combining MySQL `information_schema.columns`, `statistics`, and MySQL 8 `column_statistics` rows into
  Stage 1B `::column-stats-entry` maps."
  [column-rows cardinality-rows histogram-rows]
  (let [card-map (into {}
                       (keep (fn [{:keys [table_name column_name cardinality]}]
                               (when (and (not (str/blank? table_name))
                                          (not (str/blank? column_name))
                                          (some? cardinality))
                                 [[table_name column_name] (double cardinality)])))
                       cardinality-rows)
        hist-map (into {}
                       (keep (fn [{:keys [table_name column_name histogram_json histogram]}]
                               (when-let [parsed (parse-mysql-histogram-json (or histogram_json histogram))]
                                 (when (and (not (str/blank? table_name))
                                            (not (str/blank? column_name)))
                                   [[table_name column_name] parsed]))))
                       histogram-rows)
        col-map  (into {}
                       (keep (fn [{:keys [table_name column_name column_type column_default]}]
                               (when (and (not (str/blank? table_name))
                                          (not (str/blank? column_name)))
                                 (let [enums (parse-mysql-enum-or-set-values column_type)
                                       dflt  (when (and (some? column_default)
                                                        (not (str/blank? (str column_default))))
                                               (str column_default))]
                                   (when (or (seq enums) dflt)
                                     [[table_name column_name]
                                      (cond-> {}
                                        (seq enums) (assoc :native-enum-values enums)
                                        dflt        (assoc :default-expression dflt))])))))
                       column-rows)
        all-keys (sort (distinct (concat (keys col-map) (keys card-map) (keys hist-map))))]
    (->> all-keys
         (keep (fn [[table-name col-name :as k]]
                 (let [col-info (get col-map k)
                       card     (get card-map k)
                       hist     (get hist-map k)
                       merged   (merge (when (some? card) {:distinct-count-estimate card})
                                       col-info
                                       hist)]
                   (when (seq merged)
                     (merge {:table-schema nil
                             :table-name   table-name
                             :column-name  col-name}
                            merged)))))
         vec)))

(defmethod driver/describe-column-stats :mysql
  [driver database & {:keys [table-names]}]
  (let [table-allow (when (seq (remove nil? table-names)) (set (remove nil? table-names)))
        filter-tbl  (fn [rows]
                      (if table-allow
                        (filter #(contains? table-allow (:table_name %)) rows)
                        rows))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [col-res  (driver.s/collect-capability
                       "information_schema.columns"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT table_name, column_name, column_type, column_default"
                               " FROM information_schema.columns"
                               " WHERE table_schema = DATABASE()")]))
             card-res (driver.s/collect-capability
                       "information_schema.statistics"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT table_name, column_name, MAX(cardinality) AS cardinality"
                               " FROM information_schema.statistics"
                               " WHERE table_schema = DATABASE() AND seq_in_index = 1 AND cardinality IS NOT NULL"
                               " GROUP BY table_name, column_name")]))
             hist-res (driver.s/collect-capability
                       "information_schema.column_statistics"
                       #(jdbc/query
                         {:connection conn}
                         [(str "SELECT table_name, column_name, CAST(histogram AS CHAR) AS histogram_json"
                               " FROM information_schema.column_statistics"
                               " WHERE schema_name = DATABASE()")]))]
         {:capabilities {"columns_and_enums" (:capability col-res)
                         "index_cardinality" (:capability card-res)
                         "column_statistics" (:capability hist-res)}
          :columns      (mysql-column-stats-rows->entries
                         (filter-tbl (:rows col-res))
                         (filter-tbl (:rows card-res))
                         (filter-tbl (:rows hist-res)))})))))

(defn mysql-io-waits-rows->entries
  "Pure helper converting MySQL `performance_schema.table_io_waits_summary_by_table` rows into Stage 1B usage entries."
  [io-rows]
  (->> io-rows
       (keep (fn [{:keys [table_name count_read]}]
               (when-not (str/blank? table_name)
                 {:table-schema nil
                  :table-name   table_name
                  :usage        {:external_read_count_30d (long (or count_read 0))}})))
       vec))

(defmethod driver/describe-usage-and-lineage :mysql
  [driver database & {:keys [table-names]}]
  (let [table-allow (when (seq (remove nil? table-names)) (set (remove nil? table-names)))]
    (sql-jdbc.execute/do-with-connection-with-options
     driver database nil
     (fn [^Connection conn]
       (let [io-res (driver.s/collect-capability
                     "performance_schema.table_io_waits_summary_by_table"
                     #(jdbc/query
                       {:connection conn}
                       [(str "SELECT object_name AS table_name, count_read"
                             " FROM performance_schema.table_io_waits_summary_by_table"
                             " WHERE object_schema = DATABASE()")]))
             rows   (if table-allow
                      (filter #(contains? table-allow (:table_name %)) (:rows io-res))
                      (:rows io-res))]
         {:capabilities {"table_io_waits" (:capability io-res)}
          :tables       (mysql-io-waits-rows->entries rows)})))))
