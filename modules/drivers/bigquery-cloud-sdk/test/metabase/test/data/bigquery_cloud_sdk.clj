(ns metabase.test.data.bigquery-cloud-sdk
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [java-time.api :as t]
   [medley.core :as m]
   [metabase.driver :as driver]
   [metabase.driver.bigquery-cloud-sdk :as bigquery]
   [metabase.driver.ddl.interface :as ddl.i]
   [metabase.driver.sql.test-util.unique-prefix :as sql.tu.unique-prefix]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.sync.util :as sync-util]
   [metabase.test.data.impl :as data.impl]
   [metabase.test.data.interface :as tx]
   [metabase.test.data.sql :as sql.tx]
   [metabase.transforms.test-util :as transforms.test-util]
   [metabase.util :as u]
   [metabase.util.date-2 :as u.date]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms])
  (:import
   (com.google.api.client.googleapis.json
    GoogleJsonResponseException)
   (com.google.cloud.bigquery
    BigQuery
    BigQuery$DatasetDeleteOption
    BigQuery$DatasetOption
    BigQuery$TableListOption
    BigQuery$TableOption
    BigQueryException
    DatasetId
    DatasetInfo
    Field
    Field$Mode
    InsertAllRequest
    InsertAllRequest$RowToInsert
    InsertAllResponse
    LegacySQLTypeName
    Schema
    StandardTableDefinition
    TableId
    TableInfo)))

(set! *warn-on-reflection* true)

(sql.tx/add-test-extensions! :bigquery-cloud-sdk)

;;; ----------------------------------------------- Connection Details -----------------------------------------------

(defn normalize-name
  "Returns a normalized name for a test database or table"
  [identifier]
  (str/replace (name identifier) "-" "_"))

(mr/def ::dataset-id
  [:and
   [:string {:min 1, :max 1024}]
   [:re
    {:error/message "Dataset IDs must be alphanumeric (plus underscores)"}
    #"^[\w_]+$"]])

(defn- already-qualified? [database-name]
  (and (string? database-name)
       (or (str/starts-with? database-name "temp_")
           (str/starts-with? database-name "sha_"))))

(def ^:private to-cleanup (atom #{}))

(mu/defn test-dataset-id :- ::dataset-id
  "Prepend `database-name` with the hash of the db-def so we don't stomp on any other jobs running at the same
  time."
  [{:keys [database-name options] :as db-def} :- tx/DatabaseDefinitionSchema]
  (cond (already-qualified? database-name) database-name
        (:static options) (str "sha_" (tx/hash-dataset (update db-def :options
                                                               dissoc :static))
                               "_" (normalize-name database-name))
        :else (let [name (sql.tu.unique-prefix/unique-prefix (normalize-name database-name))]
                (swap! to-cleanup conj name)
                name)))

(defn- test-db-details []
  (if tx/*use-routing-details*
    {:service-account-json (tx/db-test-env-var :bigquery-cloud-sdk :service-account-json-routing)}
    {:project-id           (tx/db-test-env-var :bigquery-cloud-sdk :project-id)
     :service-account-json (tx/db-test-env-var :bigquery-cloud-sdk :service-account-json)}))

(defn- bigquery
  "Get an instance of a `Bigquery` client."
  ^BigQuery []
  (#'bigquery/database-details->client (test-db-details)))

(defn execute-respond [_ rows]
  (into [] rows))

(defn project-id
  "BigQuery project ID that we're using for tests, either from the env var `MB_BIGQUERY_TEST_PROJECT_ID`, or if that is
  not set, from the BigQuery client instance itself (which ultimately comes from the value embedded in the service
  account JSON)."
  ^String []
  (let [details (test-db-details)
        bq      (bigquery)]
    (or (:project-id details) (.. bq getOptions getProjectId))))

(defmethod tx/dbdef->connection-details :bigquery-cloud-sdk
  [_driver _context db-def]
  (assoc (test-db-details)
         :dataset-filters-type "inclusion"
         :dataset-filters-patterns (test-dataset-id db-def)
         :include-user-id-and-hash true))

(defmethod driver/database-supports? [:bigquery-cloud-sdk :test/dynamic-dataset-loading]
  [_driver _feature _database] false)

;; BigQuery supports neither `:rename` nor `:atomic-renames`, so a Python transform drops its target and recreates it.
(defmethod driver/database-supports? [:bigquery-cloud-sdk :test/python-transforms-without-renames]
  [_driver _feature _database] true)

;;; -------------------------------------------------- Loading Data --------------------------------------------------

(mu/defmethod sql.tx/qualified-name-components :bigquery-cloud-sdk
  ([driver db-name]
   (if (some-> db-name (str/starts-with? "sha_"))
     [db-name]
     [(test-dataset-id (tx/get-dataset-definition (or data.impl/*dbdef-used-to-create-db* (tx/default-dataset driver))))]))
  ([driver
    db-name    :- :string
    table-name :- :string]
   (into (sql.tx/qualified-name-components driver db-name) [table-name]))
  ([driver
    db-name    :- :string
    table-name :- :string
    field-name :- :string]
   (into (sql.tx/qualified-name-components driver db-name table-name) [field-name])))

(defmethod ddl.i/format-name :bigquery-cloud-sdk
  [_driver table-or-field-name]
  (str/replace table-or-field-name #"-" "_"))

(mu/defn- create-dataset! [^String dataset-id :- ::dataset-id]
  (.create (bigquery) (DatasetInfo/of (DatasetId/of (project-id) dataset-id)) (u/varargs BigQuery$DatasetOption))
  (log/info (u/format-color 'blue "Created BigQuery dataset `%s.%s`." (project-id) dataset-id)))

(defn execute!
  "Execute arbitrary (presumably DDL) SQL statements against the test project. Waits for statement to complete, throwing
  an Exception if it fails."
  [format-string & args]
  (driver/with-driver :bigquery-cloud-sdk
    (let [sql (apply format format-string args)]
      (log/infof "[BigQuery] %s\n" sql)
      (flush)
      (#'bigquery/execute-bigquery execute-respond (test-db-details) sql [] nil))))

(defn execute-params!
  "Execute arbitrary (presumably DDL) SQL statements against the test project. Waits for statement to complete, throwing
  an Exception if it fails."
  [sql params]
  (driver/with-driver :bigquery-cloud-sdk
    (log/infof "[BigQuery] %s\n" sql)
    (flush)
    (#'bigquery/execute-bigquery execute-respond (test-db-details) sql params nil)))

(defn- destroy-dataset! [^String dataset-id]
  {:pre [(seq dataset-id)]}
  ;; the printlns below are on purpose because we want them to show up when running tests, even on CI, to make sure this
  ;; stuff is working correctly. We can change it to `log` in the future when we're satisfied everything is working as
  ;; intended -- Case
  (tx/print-progress! :bigquery-cloud-sdk "deleting %s" dataset-id)
  (when (= dataset-id (test-dataset-id (tx/get-dataset-definition (data.impl/resolve-dataset-definition *ns* 'test-data))))
    (throw (Exception. "tried to delete test-data")))
  (.delete (bigquery) dataset-id (u/varargs
                                   BigQuery$DatasetDeleteOption
                                   [(BigQuery$DatasetDeleteOption/deleteContents)]))
  ;; TODO: drop the test tracking table once 58 and 64 are EOL
  (execute-params!
   (format "DELETE FROM `%s.metabase_test_tracking.datasets` WHERE `name` = ?"
           (project-id))
   [dataset-id])
  (log/infof "Deleted BigQuery dataset `%s.%s`." (project-id) dataset-id))

(defn base-type->bigquery-type [base-type]
  (let [types {:type/BigInteger     :INTEGER
               :type/Boolean        :BOOLEAN
               :type/Date           :DATE
               :type/DateTime       :DATETIME
               :type/DateTimeWithTZ :TIMESTAMP
               :type/Decimal        :BIGNUMERIC
               :type/Dictionary     :RECORD
               :type/Float          :FLOAT
               :type/Integer        :INTEGER
               :type/Text           :STRING
               :type/Time           :TIME}]
    (or (get types base-type)
        (some base-type->bigquery-type (parents base-type)))))

;; Fields must contain only letters, numbers, spaces, and underscores, start with a letter or underscore, and be at most 128
;; characters long.
(def ^:private ValidFieldName
  [:re #"^[A-Za-z_](\w| ){0,127}$"])

(mu/defn- valid-field-name :- ValidFieldName
  ^String [field-name :- ::lib.schema.common/non-blank-string]
  field-name)

(defn- field-definitions->Fields [field-definitions]
  (into
   []
   (map (fn [{:keys [field-name base-type nested-fields collection-type field-comment]}]
          (let [field-type (or (some-> collection-type base-type->bigquery-type)
                               (base-type->bigquery-type base-type)
                               (let [message (format "Don't know what BigQuery type to use for base type: %s" base-type)]
                                 (log/error (u/format-color 'red message))
                                 (throw (ex-info message {:metabase.util/no-auto-retry? true}))))
                builder (Field/newBuilder
                         (valid-field-name field-name)
                         (LegacySQLTypeName/valueOf (name field-type))
                         ^"[Lcom.google.cloud.bigquery.Field;" (into-array Field (field-definitions->Fields nested-fields)))]
            (cond-> builder
              (isa? :type/Collection base-type) (.setMode Field$Mode/REPEATED)
              (not (str/blank? field-comment))  (.setDescription ^String field-comment)
              :always (.build)))))
   field-definitions))

(defn- create-table*!
  [dataset-id table-id field-definitions table-comment]
  (let [tbl-id         (TableId/of dataset-id table-id)
        schema         (Schema/of (u/varargs Field (field-definitions->Fields (cons {:field-name "id"
                                                                                     :base-type :type/Integer}
                                                                                    field-definitions))))
        ^TableInfo tbl (cond-> (TableInfo/newBuilder tbl-id (StandardTableDefinition/of schema))
                         (not (str/blank? table-comment)) (.setDescription ^String table-comment)
                         :always                          (.build))]
    (.create (bigquery) tbl (u/varargs BigQuery$TableOption))))

(mu/defn- create-table!
  [^String dataset-id :- ::lib.schema.common/non-blank-string
   ^String table-id :- ::lib.schema.common/non-blank-string
   field-definitions :- [:sequential (ms/InstanceOfClass metabase.test.data.interface.FieldDefinition)]
   table-comment :- [:maybe ::lib.schema.common/non-blank-string]]
  (create-table*! dataset-id table-id field-definitions table-comment)
  ;; now verify that the Table was created
  (.listTables (bigquery) dataset-id (u/varargs BigQuery$TableListOption))
  (log/info (u/format-color 'blue "Created BigQuery table `%s.%s.%s`." (project-id) dataset-id table-id)))

(defn- table-row-count ^Integer [^String dataset-id, ^String table-id]
  (let [sql (format "SELECT count(*) FROM `%s.%s.%s`" (project-id) dataset-id table-id)]
    (ffirst (#'bigquery/execute-bigquery execute-respond (test-db-details) sql [] nil))))

(defprotocol ^:private Insertable
  (^:private ->insertable [this]
    "Convert a value to an appropriate Google type when inserting a new row."))

(extend-protocol Insertable
  nil
  (->insertable [_] nil)

  Object
  (->insertable [this] this)

  clojure.lang.Keyword
  (->insertable [k]
    (u/qualified-name k))

  java.time.temporal.Temporal
  (->insertable [t]
    ;; BigQuery will barf if you try to specify greater than microsecond precision.
    (u.date/format-sql (t/truncate-to t :micros)))

  java.time.LocalDate
  (->insertable [t]
    (u.date/format-sql t))

  ;; normalize to UTC. BigQuery normalizes it anyway and tends to complain when inserting values that have an offset
  java.time.OffsetDateTime
  (->insertable [t]
    (->insertable (t/local-date-time (t/with-offset-same-instant t (t/zone-offset 0)))))

  ;; for whatever reason the `date time zone-id` syntax that works in SQL doesn't work when loading data
  java.time.ZonedDateTime
  (->insertable [t]
    (->insertable (t/offset-date-time t)))

  ;; normalize to UTC, since BigQuery doesn't support TIME WITH TIME ZONE
  java.time.OffsetTime
  (->insertable [t]
    (->insertable (t/local-time (t/with-offset-same-instant t (t/zone-offset 0))))))

(defn- ->json [row-map]
  (into {} (for [[k v] row-map]
             [(name k) (->insertable v)])))

(defn- rows->request ^InsertAllRequest [^String dataset-id ^String table-id row-maps]
  (let [insert-rows (map (fn [r]
                           (InsertAllRequest$RowToInsert/of (str (get r :id)) (->json r))) row-maps)]
    (InsertAllRequest/of (TableId/of dataset-id table-id) (u/varargs InsertAllRequest$RowToInsert insert-rows))))

(def ^:private max-rows-per-request
  "Max number of rows BigQuery lets us insert at once."
  10000)

(defn- insert-data! [^String dataset-id ^String table-id row-maps]
  {:pre [(seq dataset-id) (seq table-id) (sequential? row-maps) (seq row-maps) (every? map? row-maps)]}
  (doseq [chunk (partition-all max-rows-per-request row-maps)
          :let  [_                           (log/infof "Inserting %d rows like\n%s"
                                                        (count chunk)
                                                        (u/pprint-to-str (first chunk)))
                 req                         (rows->request dataset-id table-id chunk)
                 ^InsertAllResponse response (.insertAll (bigquery) req)]]
    (log/info  (u/format-color 'blue "Sent request to insert %d rows into `%s.%s.%s`"
                               (count (.getRows req))
                               (project-id) dataset-id table-id))
    (when (seq (.getInsertErrors response))
      (log/errorf "Error inserting rows: %s" (u/pprint-to-str (seq (.getInsertErrors response))))
      (throw (ex-info "Error inserting rows"
                      {:errors                       (seq (.getInsertErrors response))
                       :metabase.util/no-auto-retry? true
                       :rows                         row-maps
                       :data                         (.getRows req)}))))
  ;; Wait up to 120 seconds for all the rows to be loaded and become available by BigQuery
  (let [max-wait-seconds   120
        expected-row-count (count row-maps)]
    (log/infof "Waiting for %d rows to be loaded..." expected-row-count)
    (loop [seconds-to-wait-for-load max-wait-seconds]
      (let [actual-row-count (table-row-count dataset-id table-id)]
        (cond
          (= expected-row-count actual-row-count)
          (do
            (log/infof "Loaded %d rows in %d seconds." expected-row-count (- max-wait-seconds seconds-to-wait-for-load))
            :ok)

          (> seconds-to-wait-for-load 0)
          (do (Thread/sleep 1000)
              (log/info ".")
              (recur (dec seconds-to-wait-for-load)))

          :else
          (let [error-message (format "Failed to load table data for `%s.%s.%s`: expected %d rows, loaded %d"
                                      (project-id) dataset-id table-id expected-row-count actual-row-count)]
            (log/error (u/format-color 'red error-message))
            (throw (ex-info error-message {:metabase.util/no-auto-retry? true}))))))))

(defn- tabledef->prepared-rows
  "Convert `table-definition` to a format appropriate for passing to `insert-data!`."
  [{:keys [field-definitions rows]}]
  {:pre [(every? map? field-definitions) (sequential? rows) (seq rows)]}
  (let [field-names (map :field-name field-definitions)]
    (for [[i row] (m/indexed rows)]
      (assoc (zipmap field-names row)
             :id (inc i)))))

(defn- load-tabledef! [dataset-id {:keys [table-name field-definitions table-comment], :as tabledef}]
  (let [table-name (normalize-name table-name)]
    (create-table! dataset-id table-name field-definitions table-comment)
    (when (seq (:rows tabledef))
      ;; retry the `insert-data!` step up to 5 times because it seems to fail silently a lot. Since each row is given a
      ;; unique key it shouldn't result in duplicates.
      (loop [num-retries 5]
        (let [^Throwable e (try
                             (insert-data! dataset-id table-name (tabledef->prepared-rows tabledef))
                             nil
                             (catch Throwable e
                               e))]
          (when e
            (if (pos? num-retries)
              (recur (dec num-retries))
              (throw e))))))))

(defn- drop-orphan! [server dry-run? name]
  (try
    (when-not dry-run?
      (destroy-dataset! name))
    {:server server :name name :status :deleted}
    (catch Exception e
      {:server server :name name :status :failed :error (ex-message e)})))

(defn- gc-tracked-datasets!
  "Datasets created by CI runs from older versions still use the tracking table. Until
  we stop supporting version 58 and 63 we'll have to keep GCing these, but we handle them
  in a separate function so they'll be easier to delete later."
  [hours dry-run?]
  (mapv (fn [[dataset-name]] (drop-orphan! (project-id) dry-run? dataset-name))
        (execute! (str "(SELECT `name` FROM `%s.metabase_test_tracking.datasets`"
                       " WHERE `name` LIKE '%2$s'"
                       " AND `accessed_at` < TIMESTAMP_ADD(CURRENT_TIMESTAMP(), INTERVAL -%d hour))"
                       " UNION ALL "
                       "(select schema_name from `%1$s`.INFORMATION_SCHEMA.SCHEMATA d
                           where d.schema_name not in (select name from `%1$s.metabase_test_tracking.datasets`)
                           and creation_time < TIMESTAMP_ADD(CURRENT_TIMESTAMP(), INTERVAL -%d hour))")
                  (project-id) hours hours)))

;; [[execute-params!]] returns each row as a vector, so the name is its first value.
(defn- old-temp-dataset-names
  "Dataset names from the `schema_name` rows of [[tx/gc-orphans!]] that are more than `hours` old."
  [hours rows]
  (into [] (comp (map first) (filter (partial sql.tu.unique-prefix/old-temp-dataset? hours))) rows))

(defmethod tx/gc-orphans! :bigquery-cloud-sdk
  [_driver {:keys [hours tracked? dry-run?]}]
  (->> (execute-params!
        (format "select schema_name from `%s`.%s where schema_name like 'temp_%%'"
                (project-id) "INFORMATION_SCHEMA.SCHEMATA") [])
       (old-temp-dataset-names hours)
       (mapv (partial drop-orphan! (project-id) dry-run?))
       (concat (and tracked? (gc-tracked-datasets! hours dry-run?)))))

(defmethod tx/count-datasets :bigquery-cloud-sdk
  [_driver]
  (let [project (project-id)]
    {project (ffirst (execute! "SELECT COUNT(*) FROM `%s`.INFORMATION_SCHEMA.SCHEMATA"
                               project))}))

(defn database-exists?!
  [db-def]
  (->>
   (execute-params!
    (format "select true from `%s`.INFORMATION_SCHEMA.SCHEMATA where schema_name = ?"
            (project-id))
    [(test-dataset-id db-def)])
   ffirst))

(defn- get-existing-tables [dataset-id]
  (let [sql (format "SELECT table_name FROM %s.%s.INFORMATION_SCHEMA.TABLES"
                    (project-id) dataset-id)]
    (set (map first (execute! sql)))))

(defmethod tx/dataset-already-loaded? :bigquery-cloud-sdk
  [_driver db-def]
  (and (database-exists?! db-def)
       (set/subset? (set (map :table-name (:table-definitions db-def)))
                    (set (get-existing-tables (test-dataset-id db-def))))))

(defmethod tx/create-db! :bigquery-cloud-sdk
  [driver {:keys [database-name table-definitions options] :as db-def} & _]
  {:pre [(seq database-name) (sequential? table-definitions)]}
  ;; re-enable this again once things are stable; for now let's just completely
  ;; excise this potential source of unreliability
  (comment (delete-old-datasets-if-needed!))
  (let [dataset-id (test-dataset-id db-def)]
    (when-not (database-exists?! db-def)
      (create-dataset! dataset-id))
    ;; now create tables and load data.
    (let [existing-tables (get-existing-tables dataset-id)]
      (doseq [tabledef table-definitions
              :when (not (existing-tables (:table-name tabledef)))]
        (try
          (load-tabledef! dataset-id tabledef)
          (catch BigQueryException e
            (when-not (= 409 (.getCode e))
              (throw e)))
          (catch GoogleJsonResponseException e
            (when-not (= 409 (.getCode (.getDetails e)))
              (throw e))))))
    (doseq [native-ddl (:native-ddl options)]
      (apply execute! (sql.tx/compile-native-ddl driver native-ddl)))
    (log/info (u/format-color 'green "Successfully created %s." (pr-str dataset-id)))))

(defmethod tx/destroy-db! :bigquery-cloud-sdk
  [_ db-def]
  (destroy-dataset! (test-dataset-id db-def)))

(defmethod tx/aggregate-column-info :bigquery-cloud-sdk
  ([driver aggregation-type]
   (merge
    ((get-method tx/aggregate-column-info :sql-jdbc/test-extensions) driver aggregation-type)
    (when (#{:count :cum-count} aggregation-type)
      {:base_type :type/Integer})))

  ([driver aggregation-type field]
   (merge
    ((get-method tx/aggregate-column-info :sql-jdbc/test-extensions) driver aggregation-type field)
    ;; BigQuery averages, standard deviations come back as Floats. This might apply to some other ag types as well;
    ;; add them as we come across them.
    (when (#{:avg :stddev} aggregation-type)
      {:base_type :type/Float})
    (when (#{:count :cum-count} aggregation-type)
      {:base_type :type/Integer}))))

(defmethod tx/create-view-of-table! :bigquery-cloud-sdk
  [driver database view-name table-name options]
  (apply execute! (sql.tx/create-view-of-table-sql driver database view-name table-name options)))

(defmethod tx/drop-view! :bigquery-cloud-sdk
  [driver database view-name options]
  (apply execute! (sql.tx/drop-view-sql driver database view-name options)))

(defmethod transforms.test-util/delete-schema! :bigquery-cloud-sdk [_driver _db schema]
  (destroy-dataset! schema))

(comment
  "REPL utilities for static datasets"
  (destroy-dataset! (test-dataset-id (tx/get-dataset-definition (data.impl/resolve-dataset-definition *ns* 'test-data))))
  (database-exists?! (tx/get-dataset-definition (data.impl/resolve-dataset-definition *ns* 'test-data))))

(defn ^:private get-test-data-name
  []
  (test-dataset-id
   (tx/get-dataset-definition (or data.impl/*dbdef-used-to-create-db*
                                  (tx/default-dataset :bigquery-cloud-sdk)))))

(defmethod sql.tx/session-schema :bigquery-cloud-sdk [_driver] (get-test-data-name))

;;; --------------------------------------------------- Fake Sync ---------------------------------------------------

;; Fake sync writes the Table and Field rows of a test dataset from its definition, without asking BigQuery. A real
;; sync costs about three seconds for each dataset in each test JVM. Master and release branches keep the real sync,
;; so a sync regression still fails there.
(defmethod driver/database-supports? [:bigquery-cloud-sdk :test/use-fake-sync]
  [_driver _feature _database]
  (not (tx/on-master-or-release-branch?)))

(defmethod tx/fake-sync-dataset? :bigquery-cloud-sdk
  [_driver {:keys [table-definitions]}]
  ;; A real sync writes a Field for each column nested in a RECORD, and types a repeated column as an array. Fake sync
  ;; writes one row for each top-level field definition, typed by its base type. `geographical-tips` is the one
  ;; dataset with such columns.
  (not-any? (some-fn :nested-fields :collection-type)
            (mapcat :field-definitions table-definitions)))

(defmethod tx/fake-sync-table-name :bigquery-cloud-sdk
  [_driver _database-name table-name]
  ;; Each test dataset has a BigQuery dataset of its own, so table names carry no dataset prefix.
  (normalize-name table-name))

(defmethod tx/fake-sync-database-type :bigquery-cloud-sdk
  [_driver base-type]
  (name (base-type->bigquery-type base-type)))

(defmethod tx/fake-sync-base-type :bigquery-cloud-sdk
  [driver base-type]
  ;; Sync derives the base type from the column's BigQuery type, which is coarser than the type in the definition:
  ;; `:type/BigInteger` comes back as `:type/Integer`, and `:type/DateTimeWithTZ` as `:type/DateTimeWithLocalTZ`.
  (#'bigquery/database-type->base-type (tx/fake-sync-database-type driver base-type)))

(defmethod tx/fake-sync-native-base-type :bigquery-cloud-sdk
  [_driver native-type]
  (#'bigquery/database-type->base-type native-type))

(defn- fake-sync-field-row
  "`field-row` with the columns that a real sync of BigQuery fills in and a field definition does not have."
  [{:keys [base_type], :as field-row}]
  ;; Sync decides this from the semantic type that the driver reports, and BigQuery reports none.
  (let [has-field-values (when (sync-util/can-be-list? base_type nil)
                           :auto-list)]
    (assoc field-row
           ;; no test dataset has a partitioned table
           :database_partitioned false
           :has_field_values     has-field-values)))

(defmethod tx/fake-sync-table-rows :bigquery-cloud-sdk
  [_driver database-definition rows]
  (-> rows
      ;; The schema of a table is its BigQuery dataset, and only the whole definition says which that is. So this sets
      ;; it, and there is no [[tx/fake-sync-schema]] method, which gets the name alone.
      (assoc-in [:table-row :schema] (test-dataset-id database-definition))
      (assoc-in [:table-row :database_require_filter] false)
      (update :field-rows (partial mapv fake-sync-field-row))))
