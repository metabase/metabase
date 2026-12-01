(ns metabase.driver.sqlite
  (:refer-clojure :exclude [mapv some])
  (:require
   [clojure.java.io :as io]
   [clojure.java.jdbc :as jdbc]
   [clojure.math :as math]
   [clojure.set :as set]
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.common :as driver.common]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql :as driver.sql]
   [metabase.driver.sql-jdbc :as sql-jdbc]
   [metabase.driver.sql-jdbc.connection :as sql-jdbc.conn]
   [metabase.driver.sql-jdbc.execute :as sql-jdbc.execute]
   [metabase.driver.sql-jdbc.sync :as sql-jdbc.sync]
   [metabase.driver.sql-jdbc.sync.common :as sql-jdbc.sync.common]
   [metabase.driver.sql-jdbc.sync.describe-table :as sql-jdbc.describe-table]
   [metabase.driver.sql.parameters.substitution :as sql.params.substitution]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.honey-sql-2 :as h2x]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [mapv some]])
  (:import
   (java.net MalformedURLException URL)
   (java.sql Connection ResultSet SQLException Types)
   (java.time LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime)
   (java.time.temporal Temporal)
   (org.sqlite SQLiteErrorCode)))

(set! *warn-on-reflection* true)

(driver/register! :sqlite, :parent #{:sql-jdbc})

(defmethod driver/display-name :sqlite
  [_driver]
  "SQLite")

(defmethod driver/connection-properties :sqlite
  [_driver]
  (into [] (mapcat u/one-or-many)
        [{:name         "db"
          :display-name (tru "Filename")
          :placeholder  "/path/to/toucan_sightings.sqlite"
          :required     true}
         driver.common/advanced-options-start
         driver.common/default-advanced-options]))

;; SQLite does not support a lot of features, so do not show the options in the interface
(doseq [[feature supported?] {:right-join                             false
                              :full-join                              false
                              :regex                                  false
                              :percentile-aggregations                false
                              :advanced-math-expressions              false
                              :standard-deviation-aggregations        false
                              :schemas                                false
                              :datetime-diff                          true
                              :expression-literals                    true
                              :now                                    true
                              :identifiers-with-spaces                true
                              ;; SQLite `LIKE` clauses are case-insensitive by default, and thus cannot be made case-sensitive. So let people know
                              ;; we have this 'feature' so the frontend doesn't try to present the option to you.
                              :case-sensitivity-string-filter-options false
                              ;; Index sync is turned off across the application as it is not used ATM.
                              :index-info                             false
                              :table-privileges                       true
                              :database-routing                       true
                              :describe-default-expr                  true
                              :describe-is-nullable                   true
                              :describe-is-generated                  true
                              :stage-ctes                             true}]
  (defmethod driver/database-supports? [:sqlite feature] [_driver _feature _db] supported?))

;; Every SQLite3 file starts with "SQLite Format 3"
;; or "** This file contains an SQLite
;; There is also SQLite2 but last 2 version was 2005
(defn- confirm-file-is-sqlite [filename]
  (with-open [reader (io/input-stream filename)]
    (let [outarr (byte-array 50)]
      (.read reader outarr)
      (let [line (String. outarr)]
        (or (str/includes? line "SQLite format 3")
            (str/includes? line "This file contains an SQLite"))))))

(defn- sqlite-uri-decode
  "`s` with each well-formed `%XX` escape decoded, as SQLite does for a `file:` URI. A malformed escape stays as it is
  without affecting the others."
  [^String s]
  (str/replace s #"(?:%[0-9A-Fa-f]{2})+"
               (fn [^String run]
                 (String. (byte-array (map #(unchecked-byte (Integer/parseInt (subs run (inc %) (+ % 3)) 16))
                                           (range 0 (count run) 3)))
                          "UTF-8"))))

(defn- file-uri-path
  "The decoded path SQLite opens for a `file:` URI with no `?`, or nil when it opens no local file. `file:/a`,
  `file:///a` and `file://localhost/a` are `/a` and `file:a` is `a`. SQLite ignores everything from `#` on, decodes
  each `%XX` escape, ends the path at a decoded NUL, and refuses any authority but an empty one or (case-sensitively)
  `localhost`."
  [uri]
  (let [path (subs (first (str/split uri #"#" 2)) (count "file:"))
        path (if (str/starts-with? path "//")
               (let [path-start (or (str/index-of path "/" 2) (count path))]
                 (when (contains? #{"" "localhost"} (subs path 2 path-start))
                   (subs path path-start)))
               path)]
    (some-> path sqlite-uri-decode (str/split #"\u0000" 2) first)))

(defn- db-local-file
  "The file on the Metabase host that SQLite opens for the `:db` detail, or nil when `:db` is not a form the driver
  supports: a plain path, or a `file:` URI, with no `?` in either.

  Every other form is unsupported: in-memory names, `:resource:` downloads, other URL schemes (`jar:`, `http:` ...), a
  `file:` URI whose authority is neither empty nor `localhost`, and anything with a `?`. sqlite-jdbc reads its own
  settings from after a `?` in a plain path as well as in a URI, and strips them from the name it opens, so with one
  the file SQLite opens is not the one these checks see. Refusing these as a whole means no SQLite or sqlite-jdbc
  option reaches a connection. SQLite matches the `file:` prefix case-sensitively, so another case is refused as a URL
  scheme, and a value starting with `:` is refused as a special name."
  [db]
  (when (and (string? db) (not (str/blank? db)) (not (str/includes? db "?")))
    (if (str/starts-with? db "file:")
      (let [path (file-uri-path db)]
        (when-not (or (str/blank? path) (= path ":memory:"))
          path))
      ;; a scheme of two or more characters, so a Windows drive letter is still a path
      (when-not (or (str/starts-with? db ":")
                    (re-find #"^[A-Za-z][A-Za-z0-9+.-]+:" db))
        db))))

(defn- db-local-files
  "Every file [[db-local-file]] names for `db`, read both as given and trimmed, so a check does not depend on whether
  whitespace around it reaches SQLite. Throws when either reading is not a supported form."
  [db]
  (let [files (map db-local-file (distinct [db (some-> db str/trim)]))]
    (when (some nil? files)
      (throw (ex-info (tru "SQLite database must be a file path or a file: URI without a \"?\".")
                      {:status-code 400})))
    (set files)))

(defn- check-db-file!
  "Throw unless SQLite may open the database `details` describe. On hosted Metabase, SQLite is only valid for the
  bundled Sample Database, which callers exempt before calling this. Otherwise `:db` must be a supported form naming a
  file on the Metabase host that `readable-paths` allows, and that `writable-paths` allows too unless the connection is
  read-only."
  [{:keys [db read-only?]}]
  (when (driver-api/is-hosted?)
    (throw (ex-info (tru "SQLite is not available as a data warehouse on Metabase Cloud.")
                    {:status-code 400})))
  (doseq [path (db-local-files db)]
    (driver-api/ensure-readable-path! path)
    (when-not read-only?
      (driver-api/ensure-writable-path! path))))

(defn- sample-database?
  "Whether `details` open the bundled Sample Database the way Metabase does: read-only, at the exact path the
  sample-data module registered."
  [{:keys [db read-only?]}]
  (boolean (and read-only?
                (driver.settings/sqlite-sample-database-path? db))))

(defmethod driver/validate-db-details! :sqlite
  [_driver details]
  ;; The bundled Sample Database is the one file Metabase itself opens, so it is exempt from the checks: it lives in the
  ;; plugins directory, which neither `readable-paths` nor a hosted instance's allowlist need cover. Two things must
  ;; both hold for the exemption here:
  ;;   - the caller is an internal flow that needs it (sync, schema refresh, fingerprinting, etc.), which wraps its
  ;;     calls in `(binding [driver.settings/*allow-testing-sqlite-connections* true] ...)`, so that a user-facing
  ;;     endpoint such as `POST /api/database` cannot create a connection to it, and
  ;;   - the details are the Sample Database's own: read-only, at the exact path the sample-data module registered.
  ;;     Sync binds the flag for every database, so the flag alone would let it open whatever `:db` a stored row
  ;;     carries, such as one written by a serialization import.
  (when-not (and driver.settings/*allow-testing-sqlite-connections*
                 (sample-database? details))
    (check-db-file! details))
  nil)

;; `:db` is a file path, not part of a URL
(defmethod driver/url-building-detail-keys :sqlite
  [driver]
  (remove #{:db} ((get-method driver/url-building-detail-keys :default) driver)))

(defmethod driver/can-connect? :sqlite
  [driver details]
  (driver/validate-db-details! driver details)
  ;; read the header of the local file the checks above validated, opened as a plain file
  (if (confirm-file-is-sqlite (io/file (db-local-file (:db details))))
    (sql-jdbc.conn/can-connect? driver details)
    false))

(defmethod driver/db-start-of-week :sqlite
  [_]
  :sunday)

(defn- read-only-open-mode
  "`open_mode` flag value that SQLite-JDBC uses for a read-only connection. Delegate to `SQLiteConfig` rather than
  hard-coding the bitmask so it tracks the driver's own definition."
  []
  (let [config (org.sqlite.SQLiteConfig.)]
    (.setReadOnly config true)
    (.getProperty (.toProperties config) "open_mode")))

(def ^:private protected-connection-properties
  "Connection properties the driver sets itself for safety. Compared case-insensitively and without any namespace: the
  client reads a property by its name alone, so `:foo/enable_load_extension` and `:ENABLE_LOAD_EXTENSION` are
  `enable_load_extension` to it, and the JSON request decoder keeps such keys."
  #{"limit_attached" "enable_load_extension" "open_mode"})

(defn- protected-property-key? [k]
  (contains? protected-connection-properties
             (u/lower-case-en (if (instance? clojure.lang.Named k) (name k) (str k)))))

(defmethod sql-jdbc.conn/connection-details->spec :sqlite
  [_ {:keys [db read-only?] :as details}]
  ;; Every connection is built from this spec, including one for a Database row that never went through a connection
  ;; test (a serialization import, or a row stored before the path settings were set), so the file checks run here too.
  ;; The Sample Database is exempt by its details alone: queries on it do not bind the testing flag.
  (when-not (sample-database? details)
    (check-db-file! details))
  (merge {:classname   "org.sqlite.JDBC"
          :subprotocol "sqlite"
          :subname     db}
         ;; a detail that names a property set below, in any spelling, would otherwise sit beside the forced value and
         ;; the client would keep whichever it read last
         (into {} (remove (comp protected-property-key? key)) (dissoc details :db :read-only?))
         ;; SQLite-JDBC can't flip a live connection to read-only, so set it at open time via `open_mode`.
         (when read-only?
           {:open_mode (read-only-open-mode)})
         ;; disallow "FDW" (connecting to other SQLite databases on the local filesystem) -- see https://github.com/metabase/metaboat/issues/152
         {:limit_attached 0
          ;; `load_extension()` runs native code from a file on the Metabase host. Set here, the property also wins over
          ;; an `enable_load_extension=true` written into the database path.
          :enable_load_extension "false"}))

(defn- url-hosts
  "The hosts `java.net.URL` would contact to read `s`, or nil when `s` is not a URL it accepts. Parsed by `URL` itself
  rather than by a pattern: it ignores leading and trailing whitespace and a `url:` prefix, and it takes the host after
  the last `@` of the authority, so any other reading of the string can name a different host than the one fetched."
  [^String s]
  (when-let [^URL url (try (URL. s) (catch MalformedURLException _ nil))]
    (if (= "jar" (.getProtocol url))
      ;; `jar:<url>!/<entry>` fetches the jar from the nested URL
      (url-hosts (first (str/split (.getPath url) #"!/" 2)))
      (let [host (str/replace (.getHost url) #"^\[(.*)\]$" "$1")]
        ;; a `file:` URL naming no host, or this one, is a local file; one naming another machine is fetched from it
        (when-not (or (str/blank? host)
                      (and (= "file" (.getProtocol url))
                           (#{"localhost" "~"} (u/lower-case-en host))))
          [host])))))

(defmethod driver/connection-parameter-hosts :sqlite
  [driver {:keys [db] :as details}]
  ;; Two things in `:db` have the client fetch the database file from a URL, and no SSH tunnel carries either, so they
  ;; are reported here, where they are checked whether or not a tunnel is in use, rather than as a connection host:
  ;;   - `:resource:<url>`, which SQLite-JDBC reads from that URL (after trying the classpath);
  ;;   - a `:db` that is itself a URL.
  ;; The file checks in [[check-db-file!]] refuse both forms before a connection opens; reporting their hosts here keeps
  ;; them under the network policy as well.
  (let [db       (when (string? db) db)
        resource (some-> db (str/trim) (->> (re-find #"(?i)^:resource:(.*)$")) second)]
    (into ((get-method driver/connection-parameter-hosts :sql-jdbc) driver details)
          cat
          [(some-> resource url-hosts)
           (some-> db url-hosts)])))

(defmethod driver/describe-table-indexes :sqlite
  [driver database table]
  (let [pk (first (sql-jdbc.execute/do-with-connection-with-options
                   driver database nil
                   (fn [conn]
                     (sql-jdbc.describe-table/get-table-pks :sqlite conn nil table))))]
    ;; In sqlite a PK will implicitly have a UNIQUE INDEX, but if the PK is integer the getIndexInfo method from
    ;; jdbc doesn't return it as indexed. so we need to manually get mark the pk as indexed here
    (cond-> ((get-method driver/describe-table-indexes :sql-jdbc) driver database table)
      (some? pk)
      (set/union #{{:type :normal-column-index
                    :value pk}}))))

;; We'll do regex pattern matching here for determining Field types because SQLite types can have optional lengths,
;; e.g. NVARCHAR(100) or NUMERIC(10,5) See also http://www.sqlite.org/datatype3.html
(def ^:private database-type->base-type
  (sql-jdbc.sync/pattern-based-database-type->base-type
   [[#"BIGINT"    :type/BigInteger]
    [#"BIG INT"   :type/BigInteger]
    [#"INT"       :type/Integer]
    [#"CHAR"      :type/Text]
    [#"TEXT"      :type/Text]
    [#"CLOB"      :type/Text]
    [#"BLOB"      :type/*]
    [#"REAL"      :type/Float]
    [#"DOUB"      :type/Float] ; codespell:ignore
    [#"FLOA"      :type/Float]
    [#"NUMERIC"   :type/Float]
    [#"DECIMAL"   :type/Decimal]
    [#"BOOLEAN"   :type/Boolean]
    [#"TIMESTAMP" :type/DateTime]
    [#"DATETIME"  :type/DateTime]
    [#"DATE"      :type/Date]
    [#"TIME"      :type/Time]]))

(defmethod sql-jdbc.sync/database-type->base-type :sqlite
  [_ database-type]
  (database-type->base-type database-type))

;; The normal SELECT * FROM table WHERE 1 <> 1 LIMIT 0 query doesn't return any information for SQLite views -- it
;; seems to be the case that the query has to return at least one row
(defmethod sql-jdbc.sync/fallback-metadata-query :sqlite
  [driver _db-name-or-nil _schema-name table-name]
  (sql.qp/format-honeysql driver {:select [:*]
                                  :from   [[(h2x/identifier :table table-name)]]
                                  :limit  1}))

(defn- selected-column-metadata
  [driver ^Connection conn table-name]
  (let [[sql & params] (sql-jdbc.sync/fallback-metadata-query driver nil nil table-name)]
    (with-open [stmt (sql-jdbc.sync.common/prepare-statement driver conn sql params)
                rs   (.executeQuery stmt)]
      (let [metadata (.getMetaData rs)]
        (into {}
              (map (fn [i]
                     [(.getColumnName metadata i)
                      {:type-name      (.getColumnTypeName metadata i)
                       :auto-increment (.isAutoIncrement metadata i)}]))
              (range 1 (inc (.getColumnCount metadata))))))))

(defn- wide-table-fields
  [driver ^Connection conn table]
  (let [table-name (:name table)
        columns    (jdbc/query {:connection conn}
                               ["SELECT name, type, \"notnull\", dflt_value, hidden FROM pragma_table_xinfo(?) ORDER BY cid"
                                table-name])
        selected   (selected-column-metadata driver conn table-name)]
    (into #{}
          (comp
           (map (fn [{:keys [name type hidden] not-null :notnull default-value :dflt_value}]
                  (let [{:keys [type-name auto-increment]} (get selected name)
                        auto-increment? (boolean auto-increment)
                        nullable?       (zero? not-null)]
                    {:name                       name
                     :database-type              (if (str/blank? type)
                                                   (or type-name "TEXT")
                                                   (-> type (str/split #"\(" 2) first str/trim u/upper-case-en))
                     :database-default           default-value
                     :database-is-auto-increment auto-increment?
                     :database-is-generated      (contains? #{2 3} hidden)
                     :database-is-nullable       nullable?
                     :database-required          (and (not nullable?)
                                                      (not auto-increment?)
                                                      (contains? #{nil "NULL" "null"} default-value))})))
           (sql-jdbc.sync/describe-table-fields-xf driver table))
          columns)))

(defmethod sql-jdbc.sync/describe-table-fields :sqlite
  [driver conn table db-name-or-nil]
  (try
    ((get-method sql-jdbc.sync/describe-table-fields :sql-jdbc) driver conn table db-name-or-nil)
    (catch SQLException e
      ;; SQLite JDBC builds a UNION ALL with a SELECT per column. Query the column metadata directly if it exceeds
      ;; SQLite's compound SELECT limit.
      (if (and (= (.getErrorCode e) (.code SQLiteErrorCode/SQLITE_ERROR))
               (str/includes? (ex-message e) "too many terms in compound SELECT"))
        (wide-table-fields driver conn table)
        (throw e)))))

(defmethod sql-jdbc.sync/current-user-table-privileges :sqlite
  [driver conn-spec & _options]
  ;; SQLite has no per-user privileges. Every table and view is readable, and a write works or fails for the whole
  ;; file, by the mode the connection was opened in.
  (sql-jdbc.execute/do-with-connection-with-options
   driver conn-spec nil
   (fn [^Connection conn]
     (let [writable? (not (.isReadOnly conn))]
       (mapv (fn [{:keys [table]}]
               {:role   nil
                :schema nil
                :table  table
                :select true
                :insert writable?
                :update writable?
                :delete writable?})
             (jdbc/query {:connection conn}
                         ["SELECT name AS \"table\" FROM sqlite_master WHERE type IN ('table','view')"]))))))

(defn- ->date [& args]
  (-> (into [:date] args)
      (h2x/with-database-type-info "date")))

(defn- ->datetime [& args]
  (-> (into [:datetime] args)
      (h2x/with-database-type-info "datetime")))

(defn- ->time [& args]
  (-> (into [:time] args)
      (h2x/with-database-type-info "time")))

(defn- strftime [format-str expr]
  [:strftime (h2x/literal format-str) expr])

;; See also the [SQLite Date and Time Functions Reference](http://www.sqlite.org/lang_datefunc.html).

;; SQLite stores datetimes as text and the QP wraps datetime literals in `DATETIME(...)` (space-separated),
;; so raw column reads (T-separated) don't compare equal to those literals. Wrap only when we can
;; confirm the expr is a table-level datetime column (via its `:database-type`) so both sides
;; normalize to the same canonical form. Nested-query outer refs lose `:database-type`; leaving them
;; alone avoids widening `DATE(...)`-typed inner projections to datetime, and keeps value-side date/time
;; literals from being wrapped in `DATETIME(DATE(...))` or `DATETIME(TIME(...))`.
(defmethod sql.qp/date [:sqlite :default]
  [_driver _unit expr]
  (if (#{"datetime" "timestamp"} (some-> (h2x/database-type expr) u/lower-case-en))
    (->datetime expr)
    expr))

(defmethod sql.qp/date [:sqlite :second]
  [_driver _unit expr]
  (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (->time (strftime "%H:%M:%S" expr))
    (->datetime (strftime "%Y-%m-%d %H:%M:%S" expr))))

(defmethod sql.qp/date [:sqlite :second-of-minute]
  [_driver _unit expr]
  (h2x/->integer (strftime "%S" expr)))

(defmethod sql.qp/date [:sqlite :minute]
  [_driver _unit expr]
  (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (->time (strftime "%H:%M" expr))
    (->datetime (strftime "%Y-%m-%d %H:%M" expr))))

(defmethod sql.qp/date [:sqlite :minute-of-hour]
  [_driver _ expr]
  (h2x/->integer (strftime "%M" expr)))

(defmethod sql.qp/date [:sqlite :hour]
  [_driver _unit expr]
  (if (h2x/database-or-effective-type-isa? expr "time" :type/Time)
    (->time (strftime "%H:00" expr))
    (->datetime (strftime "%Y-%m-%d %H:00" expr))))

(defmethod sql.qp/date [:sqlite :hour-of-day]
  [_driver _ expr]
  (h2x/->integer (strftime "%H" expr)))

(defmethod sql.qp/date [:sqlite :day]
  [_driver _ expr]
  (->date expr))

;; SQLite day of week (%w) is Sunday = 0 <-> Saturday = 6. We want 1 - 7 so add 1
(defmethod sql.qp/date [:sqlite :day-of-week]
  [_driver _ expr]
  (sql.qp/adjust-day-of-week :sqlite (h2x/->integer (h2x/inc (strftime "%w" expr)))))

(defmethod sql.qp/date [:sqlite :day-of-month]
  [_driver _ expr]
  (h2x/->integer (strftime "%d" expr)))

(defmethod sql.qp/date [:sqlite :day-of-year]
  [_driver _ expr]
  (h2x/->integer (strftime "%j" expr)))

(defmethod sql.qp/date [:sqlite :week]
  [_ _ expr]
  (let [week-extract-fn (fn [expr]
                          ;; Move back 6 days, then forward to the next Sunday
                          (->date expr
                                  (h2x/literal "-6 days")
                                  (h2x/literal "weekday 0")))]
    (sql.qp/adjust-start-of-week :sqlite week-extract-fn expr)))

(defmethod sql.qp/date [:sqlite :week-of-year-iso]
  [_driver _ expr]
  (h2x/->integer (strftime "%V" expr)))

(defmethod sql.qp/date [:sqlite :month]
  [_driver _ expr]
  (->date expr (h2x/literal "start of month")))

(defmethod sql.qp/date [:sqlite :month-of-year]
  [_driver _ expr]
  (h2x/->integer (strftime "%m" expr)))

;;    DATE(DATE(%s, 'start of month'), '-' || ((STRFTIME('%m', %s) - 1) % 3) || ' months')
;; -> DATE(DATE('2015-11-16', 'start of month'), '-' || ((STRFTIME('%m', '2015-11-16') - 1) % 3) || ' months')
;; -> DATE('2015-11-01', '-' || ((11 - 1) % 3) || ' months')
;; -> DATE('2015-11-01', '-' || 1 || ' months')
;; -> DATE('2015-11-01', '-1 months')
;; -> '2015-10-01'
(defmethod sql.qp/date [:sqlite :quarter]
  [_driver _ expr]
  (->date
   (->date expr (h2x/literal "start of month"))
   [:||
    (h2x/literal "-")
    (h2x/mod (h2x/dec (strftime "%m" expr))
             3)
    (h2x/literal " months")]))

;; q = (m + 2) / 3
(defmethod sql.qp/date [:sqlite :quarter-of-year]
  [_driver _ expr]
  (h2x// (h2x/+ (strftime "%m" expr)
                2)
         3))

(defmethod sql.qp/date [:sqlite :year]
  [_driver _ expr]
  (->date expr (h2x/literal "start of year")))

(defmethod sql.qp/date [:sqlite :year-of-era]
  [_driver _ expr]
  (h2x/->integer (strftime "%Y" expr)))

(defmethod sql.qp/add-interval-honeysql-form :sqlite
  [_driver hsql-form amount unit]
  (let [[multiplier sqlite-unit] (case unit
                                   :second  [1 "seconds"]
                                   :minute  [1 "minutes"]
                                   :hour    [1 "hours"]
                                   :day     [1 "days"]
                                   :week    [7 "days"]
                                   :month   [1 "months"]
                                   :quarter [3 "months"]
                                   :year    [1 "years"])
        modifier                 (h2x/literal (format "%+d %s" (* amount multiplier) sqlite-unit))]
    (if (#{:month :quarter :year} unit)
      (->datetime hsql-form modifier (h2x/literal "floor"))
      (->datetime hsql-form modifier))))

(defmethod sql.qp/unix-timestamp->honeysql [:sqlite :seconds]
  [_driver _precision expr]
  (->datetime expr (h2x/literal "unixepoch")))

(defn- unix-timestamp->honeysql [expr power]
  (let [divisor       (long (math/pow 10 power))
        format-string (format "%%0%dd" power)]
    [:concat
     (->datetime (h2x// expr divisor) (h2x/literal "unixepoch"))
     (h2x/literal ".")
     [:printf
      (h2x/literal format-string)
      (h2x/mod expr divisor)]]))

(defmethod sql.qp/unix-timestamp->honeysql [:sqlite :milliseconds] [_driver _precision expr] (unix-timestamp->honeysql expr 3))
(defmethod sql.qp/unix-timestamp->honeysql [:sqlite :microseconds] [_driver _precision expr] (unix-timestamp->honeysql expr 6))
(defmethod sql.qp/unix-timestamp->honeysql [:sqlite :nanoseconds]  [_driver _precision expr] (unix-timestamp->honeysql expr 9))

(defmethod sql.qp/cast-temporal-string [:sqlite :Coercion/ISO8601->DateTime]
  [_driver _semantic-type expr]
  (->datetime expr))

(defmethod sql.qp/cast-temporal-string [:sqlite :Coercion/ISO8601->Date]
  [_driver _semantic-type expr]
  (->date expr))

(defmethod sql.qp/cast-temporal-string [:sqlite :Coercion/ISO8601->Time]
  [_driver _semantic-type expr]
  (->time expr))

(defmethod sql.qp/cast-temporal-string [:sqlite :Coercion/YYYYMMDDHHMMSSString->Temporal]
  [_driver _coercion-strategy expr]
  (h2x/with-database-type-info [:concat
                                [:substr expr 1 4]
                                "-"
                                [:substr expr 5 2]
                                "-"
                                [:substr expr 7 2]
                                " "
                                [:substr expr 9 2]
                                ":"
                                [:substr expr 11 2]
                                ":"
                                [:substr expr 13 2]]
                               "timestamp"))

(defmethod sql.qp/cast-temporal-byte [:sqlite :Coercion/YYYYMMDDHHMMSSBytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/YYYYMMDDHHMMSSString->Temporal
                               (h2x/cast "TEXT" expr)))

(defmethod sql.qp/cast-temporal-byte [:sqlite :Coercion/ISO8601Bytes->Temporal]
  [driver _coercion-strategy expr]
  (sql.qp/cast-temporal-string driver :Coercion/ISO8601->DateTime
                               (h2x/cast "TEXT" expr)))

(defmethod sql.qp/->date :sqlite
  [_driver value]
  (->date value))

;; SQLite doesn't like Temporal values getting passed in as prepared statement args, so we need to convert them to
;; date literal strings instead to get things to work
;;
;; TODO - not sure why this doesn't need to be done in `->honeysql` as well? I think it's because the MBQL date values
;; are funneled through the `date` family of functions above
;;
;; TIMESTAMP FIXME — this doesn't seem like the correct thing to do for non-Dates. I think params only support dates
;; rn however
(mu/defmethod driver.sql/->prepared-substitution [:sqlite Temporal] :- driver.sql/PreparedStatementSubstitution
  [_driver date]
  ;; for anything that's a Temporal value convert it to a yyyy-MM-dd formatted date literal
  ;; string For whatever reason the SQL generated from parameters ends up looking like `WHERE date(some_field) = ?`
  ;; sometimes so we need to use just the date rather than a full ISO-8601 string
  (sql.params.substitution/make-stmt-subs "?" [(t/format "yyyy-MM-dd" date)]))

;; SQLite doesn't support `TRUE`/`FALSE`; it uses `1`/`0`, respectively; convert these booleans to numbers.
(defmethod sql.qp/->honeysql [:sqlite Boolean]
  [_ bool]
  (if bool 1 0))

(defmethod sql.qp/->honeysql [:sqlite :substring]
  [driver [_ _opts arg start length]]
  (if length
    [:substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver start) (sql.qp/->honeysql driver length)]
    [:substr (sql.qp/->honeysql driver arg) (sql.qp/->honeysql driver start)]))

(defmethod sql.qp/->honeysql [:sqlite :concat]
  [driver [_ _opts & args]]
  (into
   [:||]
   (mapv (partial sql.qp/->honeysql driver) args)))

(defmethod sql.qp/->honeysql [:sqlite :floor]
  [driver [_ _opts arg]]
  [:round (h2x/- (sql.qp/->honeysql driver arg) 0.5)])

(defmethod sql.qp/->honeysql [:sqlite :ceil]
  [driver [_ _opts arg]]
  (let [arg (sql.qp/->honeysql driver arg)]
    [:case
     ;; if we're ceiling a whole number, just cast it to an integer
     ;; [:ceil 1.0] should returns 1
     [:= [:round arg] arg] (h2x/->integer arg)
     :else                 [:round (h2x/+ arg 0.5)]]))

;; See https://sqlite.org/lang_datefunc.html

;; MEGA HACK
;;
;; if the time portion is zeroed out generate a date() instead, because SQLite isn't smart enough to compare DATEs
;; and DATETIMEs in a way that could be considered to make any sense whatsoever, e.g.
;;
;; date('2019-12-03') < datetime('2019-12-03 00:00')
(defn- zero-time? [t]
  (= (t/local-time t) (t/local-time 0)))

(defmethod sql.qp/->honeysql [:sqlite LocalDate]
  [_ t]
  [:date (h2x/literal (u.date/format-sql t))])

(defmethod sql.qp/->honeysql [:sqlite LocalDateTime]
  [driver t]
  (if (zero-time? t)
    (sql.qp/->honeysql driver (t/local-date t))
    [:datetime (h2x/literal (u.date/format-sql t))]))

(defmethod sql.qp/->honeysql [:sqlite LocalTime]
  [_ t]
  [:time (h2x/literal (u.date/format-sql t))])

(defmethod sql.qp/->honeysql [:sqlite OffsetDateTime]
  [driver t]
  (if (zero-time? t)
    (sql.qp/->honeysql driver (t/local-date t))
    [:datetime (h2x/literal (u.date/format-sql t))]))

(defmethod sql.qp/->honeysql [:sqlite OffsetTime]
  [_ t]
  [:time (h2x/literal (u.date/format-sql t))])

(defmethod sql.qp/->honeysql [:sqlite ZonedDateTime]
  [driver t]
  (if (zero-time? t)
    (sql.qp/->honeysql driver (t/local-date t))
    [:datetime (h2x/literal (u.date/format-sql t))]))

;; SQLite defaults everything to UTC
(defmethod driver/db-default-timezone :sqlite
  [_driver _database]
  "UTC")

(defmethod driver.sql/default-schema :sqlite
  [_driver _database]
  nil)

(defmethod sql-jdbc.sync/active-tables :sqlite
  [& args]
  (apply sql-jdbc.sync/post-filtered-active-tables args))

(defmethod sql.qp/current-datetime-honeysql-form :sqlite
  [_]
  [:datetime (h2x/literal :now)])

(defmethod sql.qp/datetime-diff [:sqlite :year]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 12))

(defmethod sql.qp/datetime-diff [:sqlite :quarter]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :month x y) 3))

(defmethod sql.qp/datetime-diff [:sqlite :month]
  [driver _unit x y]
  (let [extract            (fn [unit x] (sql.qp/date driver unit x))
        year-diff          (h2x/- (extract :year y) (extract :year x))
        month-of-year-diff (h2x/- (extract :month-of-year y) (extract :month-of-year x))
        total-month-diff   (h2x/+ month-of-year-diff (h2x/* year-diff 12))]
    (h2x/+ total-month-diff
           ;; total-month-diff counts month boundaries not whole months, so we need to adjust
           ;; if x<y but x>y in the month calendar then subtract one month
           ;; if x>y but x<y in the month calendar then add one month
           [:case
            [:and [:< x y] [:> (extract :day-of-month x) (extract :day-of-month y)]]
            -1
            [:and [:> x y] [:< (extract :day-of-month x) (extract :day-of-month y)]]
            1
            :else 0])))

(defmethod sql.qp/datetime-diff [:sqlite :week]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :day x y) 7))

(defmethod sql.qp/datetime-diff [:sqlite :day]
  [_driver _unit x y]
  (h2x/->integer
   (h2x/- [:julianday y (h2x/literal "start of day")]
          [:julianday x (h2x/literal "start of day")])))

(defmethod sql.qp/datetime-diff [:sqlite :hour]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :second x y) 3600))

(defmethod sql.qp/datetime-diff [:sqlite :minute]
  [driver _unit x y]
  (h2x// (sql.qp/datetime-diff driver :second x y) 60))

(defmethod sql.qp/datetime-diff [:sqlite :second]
  [_driver _unit x y]
  ;; strftime strftime('%s', <timestring>) returns the unix time as an integer.
  (h2x/- (strftime "%s" y) (strftime "%s" x)))

;; SQLite's JDBC driver is fussy and won't let you change connections to read-only after you create them. So skip that
;; step. SQLite doesn't have a notion of session timezones so don't do that either. The only thing we're doing here from
;; the default impl is setting the transaction isolation level
(defmethod sql-jdbc.execute/do-with-connection-with-options :sqlite
  [driver db-or-id-or-spec options f]
  (sql-jdbc.execute/do-with-resolved-connection
   driver
   db-or-id-or-spec
   options
   (fn [^Connection conn]
     (when-not (sql-jdbc.execute/recursive-connection?)
       (sql-jdbc.execute/set-best-transaction-level! driver conn))
     (f conn))))

;; SQLite's JDBC driver is dumb and complains if you try to call `.setFetchDirection` on the Connection
(defmethod sql-jdbc.execute/prepared-statement :sqlite
  [driver ^Connection conn ^String sql params]
  (let [stmt (.prepareStatement conn sql
                                ResultSet/TYPE_FORWARD_ONLY
                                ResultSet/CONCUR_READ_ONLY
                                ResultSet/CLOSE_CURSORS_AT_COMMIT)]
    (try
      (sql-jdbc.execute/set-parameters! driver stmt params)
      stmt
      (catch Throwable e
        (.close stmt)
        (throw e)))))

;; SQLite has no intrinsic date/time type. The sqlite-jdbc driver provides the following de-facto mappings:
;;    DATE or DATETIME => Types/DATE (only if type is int or string)
;;    TIMESTAMP => Types/TIMESTAMP (only if type is int)
;; The data itself can be stored either as
;;    1) integer (unix epoch) - this is "point in time", so no confusion about timezone
;;    2) float (julian days) - this is "point in time", so no confusion about timezone
;;    3) string (ISO8601) - zoned or unzoned depending on content, sqlite-jdbc always treat it as local time
;; Note that it is possible to store other invalid data in the column as SQLite does not perform any validation.
(defn- sqlite-handle-timestamp
  [^ResultSet rs ^Integer i]
  (let [obj (.getObject rs i)]
    (try
      (cond
        ;; For strings, use our own parser which is more flexible than sqlite-jdbc's and handles timezones correctly
        (instance? String obj) (u.date/parse obj)
        ;; For other types, fallback to sqlite-jdbc's parser
        ;; Even in DATE column, it is possible to put DATETIME, so always treat as DATETIME
        (some? obj) (t/local-date-time (.getTimestamp rs i)))
      (catch Exception _
        ;; Just return the object as is if we are unable to parse it as a date.
        ;; This can happen when there are non-date objects in the column (#71205).
        obj))))

(defmethod sql-jdbc.execute/read-column-thunk [:sqlite Types/DATE]
  [_ ^ResultSet rs _ ^Integer i]
  (fn []
    (sqlite-handle-timestamp rs i)))

(defmethod sql-jdbc.execute/read-column-thunk [:sqlite Types/TIMESTAMP]
  [_ ^ResultSet rs _ ^Integer i]
  (fn []
    (sqlite-handle-timestamp rs i)))

(defmethod sql.qp/->integer :sqlite
  [driver value]
  (sql.qp/->integer-with-round driver value))

(defmethod sql-jdbc.execute/impl-error-in-query? :sqlite
  [driver ^SQLException e]
  (or ((get-method sql-jdbc.execute/impl-error-in-query? :sql-jdbc) driver e)
      (and (nil? (.getSQLState e))
           (contains? #{(.code SQLiteErrorCode/SQLITE_ERROR)
                        (.code SQLiteErrorCode/SQLITE_CONSTRAINT)
                        (.code SQLiteErrorCode/SQLITE_MISMATCH)}
                      (.getErrorCode e)))))

(defmethod sql-jdbc/impl-query-canceled? :sqlite
  [_driver ^SQLException e]
  (= (.code SQLiteErrorCode/SQLITE_INTERRUPT) (.getErrorCode e)))

(defmethod driver/llm-sql-dialect-resource :sqlite [_]
  "metabot/prompts/dialects/sqlite.md")
