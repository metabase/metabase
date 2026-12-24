(ns metabase.driver.sql
  "Shared code for all drivers that use SQL under the hood."
  (:refer-clojure :exclude [mapv])
  (:require
   [clojure.set :as set]
   [metabase.driver :as driver]
   [metabase.driver-api.core :as driver-api]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.sql.normalize]
   [metabase.driver.sql.parameters.substitute :as sql.params.substitute]
   [metabase.driver.sql.parameters.substitution]
   [metabase.driver.sql.pivot]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.driver.sql.util :as sql.u]
   [metabase.driver.util :as driver.u]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.util :as lib.util]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.query-processor.parameters.values :as params.values]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.performance :refer [mapv]]
   [potemkin :as p]))

(comment metabase.driver.sql.parameters.substitution/keep-me
         metabase.driver.sql.normalize/keep-me ; this is so `cljr-clean-ns` and the linter don't remove the `:require`
         metabase.driver.sql.pivot/keep-me)    ; loading `sql.pivot` registers the `[:sql :pivot]` GROUPING SETS emitter

(driver/register! :sql, :abstract? true)

(doseq [feature [:advanced-math-expressions
                 :binning
                 :database-routing
                 :dependencies/native
                 :distinct-where
                 :distinct-where
                 :expression-aggregations
                 :expressions
                 :expressions/date
                 :expressions/datetime
                 :expressions/text
                 :expressions/today
                 :full-join
                 :inner-join
                 :left-join
                 :metadata/key-constraints
                 :native-parameters
                 :native-temporal-units
                 :nested-queries
                 :parameterized-sql
                 :parameters/table-reference
                 :percentile-aggregations
                 :regex
                 :right-join
                 :standard-deviation-aggregations
                 :window-functions/cumulative
                 :window-functions/offset]]
  (defmethod driver/database-supports? [:sql feature] [_driver _feature _db] true))

;; True when the driver's `run-transform!` `:rows-affected` reflects rows actually written.
;; Drivers whose CTAS count is unreliable override to false; the transforms layer then falls back
;; to a native `COUNT(*)` on the target.
(defmethod driver/database-supports? [:sql :transforms/accurate-rows-affected]
  [_driver _feature _db]
  true)

(defmethod driver/database-supports? [:sql :persist-models-enabled]
  [driver _feat db]
  (and
   (driver/database-supports? driver :persist-models db)
   (-> db :settings :persist-models-enabled)))

(defmethod driver/mbql->native :sql
  [driver query]
  (sql.qp/mbql->native driver query))

(defmethod driver/prettify-native-form :sql
  [driver native-form]
  (sql.u/format-sql-and-fix-params driver native-form))

(mu/defmethod driver/substitute-native-parameters-in-stage-method :sql :- ::lib.schema/query
  [_driver      :- :keyword
   query        :- ::lib.schema/query
   stage-number :- :int]
  (lib/update-query-stage
   query
   stage-number
   (fn [{native-query :native, :as native-stage}]
     (let [params-map            (params.values/stage->params-map query native-stage)
           referenced-card-ids   (params.values/referenced-card-ids params-map)
           parsed-query          (lib/parse-parameters native-query)
           [native-query params] (sql.params.substitute/substitute query parsed-query params-map)]
       (cond-> (assoc native-stage
                      :native native-query
                      :params params)
         (seq referenced-card-ids)
         (update :query-permissions/referenced-card-ids set/union referenced-card-ids))))))

(defmulti json-field-length
  "Return a HoneySQL expression that calculates the number of characters in a JSON field for a given driver.
  `json-field-identifier` is the Identifier ([[metabase.util.honey-sql-2/Identifier]]) for a JSON field."
  {:added "0.49.22", :arglists '([driver json-field-identifier])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod json-field-length :default
  [_driver _native-form]
  ;; we rely on this to tell if the method is implemented for this driver or not
  ::nyi)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Connection Impersonation                                          |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti default-database-role
  "The name of the default role for a given database, used for queries that do not have custom user
  impersonation rules configured for them. This must be implemented for each driver that supports user impersonation."
  {:added "0.47.0" :arglists '(^String [driver database])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod default-database-role :default
  [_ _database]
  nil)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Table identifier qualification                                            |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti table-qualification-style
  "Returns the shape of identifiers this driver emits for tables in compiled SQL. One of:

   - `:table-qualification-style/table`           — bare `table` (no current driver uses this)
   - `:table-qualification-style/schema-table`    — `schema.table` (e.g. Postgres, Redshift, H2, ClickHouse) — default
   - `:table-qualification-style/db-table`        — `db.table` (e.g. MySQL, which calls its table-containers
                                                    \"database\"; the default db name is fixed by the JDBC connection URL)
   - `:table-qualification-style/db-schema-table` — `db.schema.table` (e.g. SQL Server, BigQuery)"
  {:added "0.62.0" :arglists '([driver])}
  driver/dispatch-on-initialized-driver
  :hierarchy #'driver/hierarchy)

(defmethod table-qualification-style :default
  [_]
  :table-qualification-style/schema-table)

(defmulti db-slot-value
  "Returns the project-id / catalog string a driver places in the `db` segment of a fully-qualified
   table reference. Meaningful only for drivers whose [[table-qualification-style]] includes a `db`
   segment; returns `nil` otherwise."
  {:added "0.62.0" :arglists '([driver database])}
  (fn [driver _] driver)
  :hierarchy #'driver/hierarchy)

(defmethod db-slot-value :default
  [_ _database]
  nil)

(defmulti unqualified-names-only-in-default-schema?
  "Whether a table name without a schema, in SQL that runs on a connection opened with `details`, can name only a table
  of `default-schema`, which is the [[default-schema]] that sync stored for the Database.

  Return true only when both of these are certain:

  - The warehouse looks for such a name in one schema, so the name is an error when that schema has no such table. This
    is not so on a warehouse with a search path, or with a second schema to look in, such as `dbo` on SQL Server.
  - The connection uses `default-schema`. The stored value can be older than `details`.

  The SQL rewriter that points a query at copies of its tables refuses SQL with a name that may be a table of another
  schema. The default, false, keeps that refusal."
  {:added "0.67.0" :arglists '([driver details default-schema])}
  (fn [driver _details _default-schema] (driver/dispatch-on-initialized-driver driver))
  :hierarchy #'driver/hierarchy)

(defmethod unqualified-names-only-in-default-schema? :default
  [_driver _details _default-schema]
  false)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Transforms                                                        |
;;; +----------------------------------------------------------------------------------------------------------------+

(defn- create-table-and-insert-data!
  [driver transform-details conn-spec]
  (let [create-query (driver/compile-transform driver transform-details)]
    ;; `execute-raw-queries!` returns one `{:rows-affected N}` map per statement; the last
    ;; statement's map is the transform's row count. Return it as-is — callers propagate it.
    (last (driver/execute-raw-queries! driver conn-spec [create-query]))))

(defn- run-with-rename-tables-strategy!
  [driver database output-table transform-details conn-spec]
  (let [new-temp (driver.u/temp-table-name driver output-table)
        old-temp (driver.u/temp-table-name driver output-table)]
    (try
      (let [new-temp-details (assoc transform-details :output-table new-temp)
            result           (create-table-and-insert-data! driver new-temp-details conn-spec)]
        (driver/rename-tables! driver (:id database) {output-table old-temp
                                                      new-temp     output-table})
        (driver/drop-table! driver (:id database) old-temp)
        result)
      (catch Exception e
        (log/errorf "Failed to run transform using rename-tables strategy: %s" (ex-message e))
        (try (driver/drop-table! driver (:id database) new-temp) (catch Exception _))
        (throw e)))))

(defn- run-with-create-drop-rename-strategy!
  [driver database output-table transform-details conn-spec]
  (let [tmp-table (driver.u/temp-table-name driver output-table)]
    (try
      (let [tmp-table-details (assoc transform-details :output-table tmp-table)
            result            (create-table-and-insert-data! driver tmp-table-details conn-spec)]
        (driver/drop-table! driver (:id database) output-table)
        (driver/rename-table! driver (:id database) tmp-table output-table)
        result)
      (catch Exception e
        (log/errorf "Failed to run transform using create-drop-rename strategy: %s" (ex-message e))
        (try (driver/drop-table! driver (:id database) tmp-table) (catch Exception _))
        (throw e)))))

(defn- run-with-drop-create-fallback-strategy!
  [driver database output-table transform-details conn-spec]
  (try
    (driver/drop-table! driver (:id database) output-table)
    (create-table-and-insert-data! driver transform-details conn-spec)
    (catch Exception e
      (log/errorf "Failed to run transform using drop-create strategy: %s" (ex-message e))
      (throw e))))

;; Follows similar logic to `transfer-file-to-db :table`
(mu/defmethod driver/run-transform! [:sql :table] :- ::driver/run-transform-result
  [driver {:keys [conn-spec output-table database] :as transform-details} _opts]
  (let [table-exists? (driver/table-exists? driver database
                                            {:schema (namespace output-table)
                                             :name   (name output-table)})]
    (cond
      (or (not table-exists?)
          (driver/database-supports? driver :create-or-replace-table database))
      (create-table-and-insert-data! driver transform-details conn-spec)

      ;; Atomic renames fully supported
      (driver/database-supports? driver :atomic-renames database)
      (run-with-rename-tables-strategy! driver database output-table transform-details conn-spec)

      ;; Single rename supported, partial atomicity
      (driver/database-supports? driver :rename database)
      (run-with-create-drop-rename-strategy! driver database output-table transform-details conn-spec)

      ;; Drop then create, no atomicity
      :else
      (run-with-drop-create-fallback-strategy! driver database output-table transform-details conn-spec))))

(defn- merge-delete-query
  "DELETE the rows of `target` whose `unique-key` matches a row in `temp`.

   `delete-strategy` selects how the match is expressed:
     - `:in`     — uncorrelated `WHERE (k…) IN (SELECT k… FROM temp)`
     - `:exists` — correlated `WHERE EXISTS (SELECT 1 FROM temp WHERE temp.k = target.k …)"
  [driver target temp unique-key delete-strategy]
  (let [honeysql (case delete-strategy
                   :exists (let [temp-col   (fn [c] (keyword (name temp) c))
                                 target-col (fn [c] (keyword (name target) c))]
                             {:delete-from target
                              :where       [:exists {:select [[[:inline 1]]]
                                                     :from   [temp]
                                                     :where  (into [:and]
                                                                   (map (fn [c] [:= (temp-col c) (target-col c)]))
                                                                   unique-key)}]})
                   :in     (let [cols (mapv keyword unique-key)
                                 lhs  (if (= 1 (count cols)) (first cols) (into [:composite] cols))]
                             {:delete-from target
                              :where       [:in lhs {:select cols, :from [temp]}]}))]
    (sql.qp/format-honeysql driver honeysql)))

(defn- merge-insert-query
  "INSERT every row of `temp` into `target`."
  [driver target temp]
  (sql.qp/format-honeysql driver
                          {:insert-into [target {:select [:*] :from [temp]}]}))

(defn compile-merge
  "Returns `[sql params]` queries that upsert the rows of `select` (a compiled `{:query sql :params}`)
   into `target`. `merge-spec` is `{:unique-key [col-names] :columns [all-col-names] :delete-strategy k}`."
  [driver target select {:keys [unique-key delete-strategy] :or {delete-strategy :in}}]
  (let [temp (driver.u/temp-table-name driver target)]
    [(driver/compile-transform driver {:query select, :output-table temp})
     (merge-delete-query driver target temp unique-key delete-strategy)
     (merge-insert-query driver target temp)
     (driver/compile-drop-table driver temp)]))

(mu/defmethod driver/run-transform! [:sql :table-incremental] :- ::driver/run-transform-result
  [driver {:keys [conn-spec database output-table query] :as transform-details} {merge-opts :merge}]
  (let [table-exists? (driver/table-exists? driver database {:schema (namespace output-table)
                                                             :name   (name output-table)})]
    (cond
      ;; First run — no target yet — create it.
      (not table-exists?)
      (last (driver/execute-raw-queries! driver conn-spec [(driver/compile-transform driver transform-details)]))

      ;; Key-based upsert
      merge-opts
      (let [results (driver/execute-raw-queries!
                     driver conn-spec
                     (compile-merge driver output-table query merge-opts))]
        {:rows-affected (reduce max 0 (keep :rows-affected results))})

      ;; Append.
      :else
      (last (driver/execute-raw-queries! driver conn-spec [(driver/compile-insert driver transform-details)])))))

(defn qualified-name
  "Return the name of the target table of a transform as a possibly qualified symbol."
  [{schema :schema, table-name :name}]
  (if schema
    (keyword schema table-name)
    (keyword table-name)))

(defmethod driver/drop-schema-if-exists! :sql
  [driver conn-spec schema]
  (driver/execute-raw-queries! driver conn-spec
                               [[(format "DROP SCHEMA IF EXISTS %s CASCADE" (sql.u/quote-name driver :schema schema))]]))

(defmethod driver/drop-transform-target! [:sql :table]
  [driver database target]
  ;; driver/drop-table! takes table-name as a string, but the :sql-jdbc implementation uses
  ;; honeysql, and accepts a keyword too. This way we delegate proper escaping and qualification to honeysql.
  (driver/drop-table! driver (:id database) (qualified-name target)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Dependencies                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

(mu/defmethod driver/native-query-deps :sql :- ::driver/native-query-deps
  [driver :- :keyword
   query  :- :metabase.lib.schema/native-only-query]
  (into (driver-api/native-query-table-references query)
        (cond-> (sql-tools/referenced-tables driver query)
          (seq (lib/all-template-tags query)) (->> (remove :unresolved-table)))))

(mu/defmethod driver/native-result-metadata :sql
  [driver       :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (sql-tools/returned-columns driver native-query))

(mu/defmethod driver/validate-native-query-fields :sql :- [:set [:ref driver-api/schema.validate.error]]
  [driver       :- :keyword
   native-query :- :metabase.lib.schema/native-only-query]
  (sql-tools/validate-query driver native-query))

(mu/defn impersonated-query-refusal :- [:fn #(instance? clojure.lang.ExceptionInfo %)]
  "The [[metabase.query-processor.error-type/invalid-query]] `ex-info` refusing the impersonated native `sql`
  with `result`: `:unparseable`, `:unvalidatable` (with the validator's `reason`) or `:invalid`. `write?` says
  whether the query had to be a write statement rather than a select."
  [result :- [:enum :unparseable :unvalidatable :invalid]
   sql    :- :string
   write? :- [:maybe :boolean]
   reason :- [:maybe :string]]
  (ex-info (case result
             :unparseable   (tru "Unable to parse native query. There might be something wrong with your query.")
             :unvalidatable (tru "Unable to validate this native query on an impersonated database. Reduce the size of any large VALUES, IN, or ARRAY lists.")
             :invalid       (if write?
                              (tru "Invalid impersonated native query. Must be a single insert, update, or delete statement that Metabase can check. Metabase cannot check, for example, a call to a function that acts outside the query, such as `set_config` or `pg_sleep`.")
                              (tru "Invalid impersonated native query. Must be a single select statement that Metabase can check. Metabase cannot check, for example, a call to a function that acts outside the query, such as `set_config` or `pg_sleep`.")))
           (cond-> {:type                 qp.error-type/invalid-query
                    :impersonation/result result
                    :sql                  sql}
             reason (assoc :reason reason))))

(defn- validate-impersonated-native-stage
  "Validate one native `stage` for `driver`, returning it with `:native` replaced by the reconstructed,
  validated SQL — or throwing an [[impersonated-query-refusal]] when it must be refused.

  `admin?` users run as the full connection user and are never actually impersonated."
  [driver stage admin?]
  (let [write?    driver.settings/*impersonation-allow-write?*
        stmt-type (if write? "write" "read")
        {:keys [verdict single-stmt? sql reason error]}
        (sql-tools/validate-executable-stmt driver (:native stage) stmt-type)]
    (cond
      error
      (do
        (log/warnf "Failed to parse native query: %s" error)
        (throw (impersonated-query-refusal :unparseable (:native stage) write? nil)))

      ;; The SQL was not checked at all, as opposed to checked and found to be two statements. Admins run as
      ;; the full connection user and are never actually impersonated, so validating their native SQL
      ;; changes nothing: leave such a query untouched for them rather than refuse it. Everyone else is
      ;; refused, with the `:reason` logged so an operator has a thread to pull.
      (= verdict :unknown)
      (if admin?
        stage
        (do
          (log/warnf "Refusing impersonated native query on %s: cannot validate (%s)" driver reason)
          (throw (impersonated-query-refusal :unvalidatable (:native stage) write? reason))))

      ;; Admins may also run a single statement that is not of the required type (e.g. `SHOW TIMEZONE`),
      ;; but never more than one statement.
      (or (= verdict :allowed) (and single-stmt? admin?))
      (assoc stage :native sql)

      :else
      (throw (impersonated-query-refusal :invalid (:native stage) write? nil)))))

(defn validate-impersonated-query*
  "Validates a native query by parsing it and ensuring that it is a single statement.
   Reads `:impersonation/allow-write?` on the query to decide what to require: when truthy (set by
   [[metabase.query-processor.writeback/execute-write-query!]] for custom write actions) require a single
   write statement (insert, update, delete); otherwise require a single select statement.

   Queries that cannot be parsed are always rejected. Admins are allowed to run parseable queries that
   aren't a single select/write statement (e.g. `SHOW TIMEZONE`); non-admins are restricted to a single
   statement of the required type whose reconstruction from the parse, which is what runs, passes the same checks
   and, on Postgres, reads as one statement with `standard_conforming_strings` on, its default.

   Throws a [[metabase.query-processor.error-type/invalid-query]] `ex-info` when the query is rejected —
   including when the validator refused without checking the SQL at all (a large VALUES/IN/ARRAY list it
   would have to collapse before parsing, or an unknown dialect), which it refuses for non-admins rather
   than running a string it did not validate. Admins are exempt from that refusal: they run as the full
   connection user, so refusing a query we merely cannot collapse-then-parse changes nothing.
   Registered as the `:sql` method of [[driver/validate-impersonated-query]], so every SQL driver inherits
   it."
  [driver query]
  (let [admin? (boolean (:impersonation/admin? query))]
    ;; Walk *every* stage, including those nested inside joins — a native query used as a join source is
    ;; inlined verbatim as a sub-select, so it needs the same single-statement guard as a top-level native
    ;; stage. `walk-stages` returns nil for a stage to leave it unchanged, so non-native stages
    ;; pass straight through.
    (lib/walk-stages
     query
     (fn [_query _path stage]
       (when (lib.util/native-stage? stage)
         (validate-impersonated-native-stage driver stage admin?))))))

(defmethod driver/validate-impersonated-query :sql
  [driver query]
  (validate-impersonated-query* driver query))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                              Convenience Imports                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

(p/import-vars
 [metabase.driver.sql.parameters.substitution ->prepared-substitution PreparedStatementSubstitution]
 [metabase.driver.sql.normalize default-schema normalize-error normalize-name reserved-literal])
