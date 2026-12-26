(ns metabase-enterprise.metabot.doctor.tools.warehouse
  "The doctor tools that read the databases of this instance, the warehouses: `database_overview` for all of them, and
  `database_status` and `check_database_connection` for one. A destination database of database routing is named
  only by its id, because its name can be the value of a login attribute.

  Of the connection details, an output holds only those that [[connection-detail-keys]] names, which are not secret.
  It also holds the error text of failed tasks and connection tests as the driver writes it, which
  [[doctor.common/error-text]] shortens. A driver error can quote a connection detail that is not in that list, for
  example a JDBC URL; [[doctor.common/tool-output]] replaces each sensitive connection detail in it.
  [[metabase-enterprise.metabot.doctor.redact]] tells which data is not redacted, and why."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.common :as doctor.common]
   [metabase.driver :as driver]
   [metabase.driver.settings :as driver.settings]
   [metabase.driver.util :as driver.u]
   [metabase.metabot.tools.core :as tools]
   [metabase.task-history.core :as task-history]
   [metabase.util :as u]
   [metabase.util.json :as json]
   [metabase.warehouses.core :as warehouses]))

(set! *warn-on-reflection* true)

;;; ------------------------------------------------ database_status ------------------------------------------------

(def ^:private connection-detail-keys
  "The connection details that a doctor tool may show, in this order. It is an allowlist: the sensitive fields of a
  driver (`driver.u/sensitive-fields`) are a denylist, which misses a password in `additional-options` and a secret
  that a driver declares as a `:string` property without adding it to the default set. A key that a driver names
  differently is not shown. The `*-filters-*` keys hold the schema filter, under the name of the driver's
  `:schema-filters` property. An H2 `:db` value is a connection string that can hold credentials, so
  [[connection-detail-value]] removes them. The auth keys hold a choice of method, such as `aws-iam`, never a secret.
  `:use-conn-uri` tells that a connection string gives the connection. The connection string holds credentials, so
  it is not in this list, and [[connection-string-lines]] gives its hosts."
  [:host :hostname :port :dbname :db :service-name :sid :catalog :http-path :region :workgroup :s3_staging_dir
   :user :role :account :warehouse :project-id
   :use-conn-uri :use-auth-provider :auth-provider :auth-mode :kerberos
   :ssl :ssl-mode :ssl-use-client-auth :ssl-use-keystore :ssl-use-truststore
   :tunnel-enabled :tunnel-host :tunnel-port :tunnel-user
   :schema-filters-type :schema-filters-patterns :dataset-filters-type :dataset-filters-patterns
   :db-filters-type :db-filters-patterns])

(def ^:private sync-operation-tasks
  "The task names of the sync operations, as `metabase.sync.util/run-sync-operation` writes them. Each operation has
  one row, and each of its steps has a row of its own. One full sync writes more step rows than
  [[recent-task-count]], and other jobs (for example `persist-refresh`) also write rows with the database id. So the
  list of recent tasks shows only the operation rows, and the list of failed tasks shows the rows of every task."
  #{"sync" "analyze" "field values scanning" "refingerprint database"})

(def ^:private recent-task-count
  "How many of the newest sync operation rows of a database `database_status` shows."
  15)

(def ^:private failed-task-count
  "How many of the newest failed task history rows of each task of a database `database_status` shows. A limit for
  each task, not for all rows, keeps a task that fails often from pushing the failures of the other tasks out."
  5)

(def ^:private failure-days
  "How many days back the doctor tools read failed tasks. Task history can keep failures for months, and an old one
  reads like the cause of a problem now. A successful `sync` since then is not a cut-off, because a sync step or
  another job can still fail."
  7)

(defn- failed-since
  "The start of the window of [[failure-days]] days that ends now."
  []
  (t/minus (t/offset-date-time) (t/days failure-days)))

(defn- auto-sync-lines
  "One line that says that scheduled syncs are off, when the `disable-auto-sync` setting is on, else none. Then a
  scheduled sync or scan does not run and writes no task history row, so no rows does not show a connection problem.
  The setting has no field in the Admin settings: an admin sets it with its environment variable."
  []
  (when (warehouses/disable-auto-sync)
    [(str "Scheduled syncs and scans are off on this instance: the setting `disable-auto-sync` (environment variable "
          "`MB_DISABLE_AUTO_SYNC`) is on. No scheduled sync or scan runs, and none writes a task. A sync that someone "
          "starts by hand still runs.")]))

(def ^:private database-id-arg
  [:map {:closed true}
   [:database_id [:int {:min         1
                        :description "The id of the database. Call database_overview to find it."}]]])

(def ^:private connection-string-credential-options
  "The options of an H2 connection string that hold credentials, in lower case. H2 option names are case-insensitive."
  #{"user" "password"})

(defn- connection-detail-value
  "The value of the connection detail `k` as Metabase can show it. For a string `:db` of any engine, it removes the
  credential options from an H2 connection string such as `file:/data/h2;USER=sa;PASSWORD=secret`. It splits the
  string as `metabase.driver.h2/connection-string->file+options` does, but it does not call that function: the function
  throws on an option with no `=`, and the `:db` of another engine can be any string. A keyword, such as the
  `:auth-provider` that the Database model reads as a keyword, shows as its name."
  [k v]
  (cond
    (and (= :db k) (string? v))
    (->> (str/split v #";+")
         (remove #(contains? connection-string-credential-options
                             (u/lower-case-en (first (str/split % #"=" 2)))))
         (str/join ";"))

    (keyword? v)
    (name v)

    :else
    v))

(def ^:private certificate-properties
  "The connection properties of the drivers that hold a certificate or a key store, in this order. It is an
  allowlist, as the `:secret-kind` of a property does not tell a certificate from a private key: a private key can be a
  `:pem-cert` secret, for example the `private-key` of Snowflake. So the private keys (`ssl-key`, `client-ssl-key`,
  `private-key`, `ad-client-key`) are not in it, and an output never names them."
  ["ssl-root-cert" "ssl-client-cert" "ssl-cert" "client-ssl-cert" "ssl-keystore" "ssl-truststore"
   "ad-client-certificate"])

(def ^:private ssl-flag-keys
  "The connection details that turn on SSL or a check of a certificate or a key store."
  [:ssl :ssl-use-client-auth :ssl-use-keystore :ssl-use-truststore])

(defn- flag-on?
  "Whether the connection detail value `v` turns its flag on. A driver can store a flag as the string \"true\", and
  the Presto driver reads that string as true (`Boolean/parseBoolean`), so this function does the same."
  [v]
  (Boolean/parseBoolean (str v)))

(def ^:private conn-uri-replaced-keys
  "The connection details that the form fields give and that a connection string replaces. When `:use-conn-uri` is on,
  the MongoDB driver reads the hosts, the user and SSL from the connection string, and it does not add the SSL context
  of the form (`metabase.driver.mongo.connection/db-details->mongo-client-settings`). The form keeps the old values
  when an admin changes to a connection string, so these values are stale. `:dbname` is not in this set: the driver
  uses a non-empty `:dbname` in place of the database of the connection string
  (`metabase.driver.mongo.database/details->db-name`). When the SSH tunnel is on, `:host` and `:port` stay used: the
  driver opens the tunnel to them (`metabase.driver.sql-jdbc.connection.ssh-tunnel/include-ssh-tunnel!`), while the
  client connects to the hosts of the connection string. MongoDB is the only driver of this repository with
  `:use-conn-uri`."
  #{:host :port :user :ssl :ssl-use-client-auth})

(defn- connection-detail-lines
  "One line for each non-secret connection detail of `db` that is set and that the driver uses: when a connection
  string gives the connection, without the [[conn-uri-replaced-keys]], but with `host` and `port` when the SSH tunnel
  is on."
  [{:keys [details]}]
  (let [details (if (:use-conn-uri details)
                  (apply dissoc details (cond-> conn-uri-replaced-keys
                                          (:tunnel-enabled details) (disj :host :port)))
                  details)]
    (for [k     connection-detail-keys
          :let  [v (get details k)]
          :when (some? v)]
      (str "- " (name k) ": " (connection-detail-value k v)))))

(defn- certificate-set?
  "Whether the details hold a value for the certificate property `prop`: under its own name for a plain text property,
  such as the `ssl-cert` of MongoDB, or as `<prop>-id` for a `:secret` property. The Database model stores the value
  of a secret as a Secret, keeps only its `-id` in the details, and removes the other parts (`-value`, `-path`) when it
  reads them. The tool does not read the Secret."
  [details prop]
  (some #(not (str/blank? (str (get details (keyword (str prop %))))))
        ["" "-id"]))

(defn- certificate-lines
  "One line with the names of the certificates and key stores that are set, never their contents. When none is set, a
  line that says so, only when SSL or a certificate check is on, as then a missing certificate can cause the error."
  [{:keys [details]}]
  (let [set-props (filter #(certificate-set? details %) certificate-properties)]
    (when (or (seq set-props) (some #(flag-on? (get details %)) ssl-flag-keys))
      [(str "Certificates and key stores that are set (names only): "
            (if (seq set-props) (str/join ", " set-props) "none"))])))

(def ^:private connection-hosts-timeout-ms
  "How long [[connection-string-lines]] waits for the hosts. The hosts of a `mongodb+srv://` connection string
  need a DNS lookup."
  5000)

(defn- connection-string-lines
  "The lines of a database whose connection string gives the connection: the hosts of the connection string, as the
  driver reads them (`driver/connection-hosts`), and, when the form keeps a database name, a line that says that the
  driver uses it in place of the database of the connection string. The lines hold no user and no password of the
  connection string."
  [{:keys [engine details]}]
  (cond-> [(str "Hosts of the connection string: "
                (try
                  (let [hosts (u/with-timeout connection-hosts-timeout-ms
                                (driver/connection-hosts engine details))]
                    (if (seq hosts) (str/join ", " hosts) "none"))
                  (catch Throwable _
                    "Metabase could not read them from the connection string")))]
    (not (str/blank? (str (:dbname details))))
    (conj (str "The database name `dbname` is set, so the driver uses it in place of the database of the connection "
               "string."))))

(defn- error-entries
  "The entries of `task-details` whose key names an error, as JSON, or nil when there are none. A job that does not
  throw keeps its errors there, for example the model cache refresh in `:error-details`."
  [task-details]
  (let [entries (into {} (filter (fn [[k _]] (str/includes? (u/lower-case-en (name k)) "error"))) task-details)]
    (when (seq entries)
      (json/encode entries))))

(defn- task-error
  "The error of the failed task history row with `task-details`: the message of its exception, or the class of its
  exception, or its entries that name an error."
  [task-details]
  (str (or (:message task-details) (:exception task-details) (error-entries task-details) "no error message")))

(defn- log-count-text
  "The counts of the ERROR and WARN log lines of `logs`, the logs of a task history row, as text, or nil when it has
  none. A count includes the older lines that the row did not keep, and the text tells how many of them there are,
  because `read_task_logs` cannot show them for this row. A FATAL line counts as ERROR."
  [logs]
  (let [dropped  (:levels (some :trunc logs))
        ;; the truncation entry is not a log line itself
        kept     (frequencies (map (comp keyword :level) (remove :trunc logs)))
        count-of (fn [counts levels] (reduce + (map #(get counts % 0) levels)))]
    (not-empty
     (str/join ", " (for [[label levels] [["ERROR" [:error :fatal]] ["WARN" [:warn]]]
                          :let  [dropped-count (count-of dropped levels)
                                 total         (+ dropped-count (count-of kept levels))]
                          :when (pos? total)]
                      (str total " " label
                           (when (pos? dropped-count)
                             (str " (" dropped-count " of them not kept)"))))))))

(defn- task-line
  "One task history row as text: the task, its status, its start and end, its id and the counts of its ERROR and WARN
  log lines, and the error of a failed row."
  [{:keys [id task status started_at ended_at task_details logs]}]
  (str "- " task ": " (name status)
       ", started " (doctor.common/format-time started_at)
       ", ended " (doctor.common/format-time ended_at)
       ", task " id
       (when-let [counts (log-count-text logs)]
         (str ", log lines: " counts))
       (when (= :failed status)
         (str ": " (doctor.common/error-text (task-error task_details))))))

(defn- task-lines [title rows]
  (cons title (or (seq (map task-line rows)) ["- none"])))

(defn- scheduled-sync-disabled?
  "Whether scheduled sync and analyze is disabled for `db`."
  [db]
  (and (map? (:settings db))
       (false? (:database-enable-scheduled-sync (:settings db)))))

(defn- database-status
  "The non-secret connection details, the sync state and the newest task history of `db`, as text for the model."
  [{:keys [id engine initial_sync_status is_sample] :as db}]
  (str/join
   "\n"
   (concat
    [(str "Database: " (doctor.common/database-label db) (when is_sample ", the Sample Database"))
     (str "Engine: " (name engine))
     "Connection details (only those that are not secret; passwords, keys and certificates are never shown):"]
    (or (seq (connection-detail-lines db)) ["- none of the common ones are set"])
    ;; With a connection string, the MongoDB driver does not use the certificates of the form.
    (if (:use-conn-uri (:details db))
      (connection-string-lines db)
      (certificate-lines db))
    [(str "Initial sync: " (or initial_sync_status "unknown"))]
    (when (scheduled-sync-disabled? db)
      [(str "Scheduled sync and analyze is disabled for this database (`database-enable-scheduled-sync` is false). "
            "Field-value scans and manual syncs still run.")])
    (task-lines (str "Newest sync and scan operations of this database, newest first (up to " recent-task-count "):")
                (task-history/database-task-histories id sync-operation-tasks recent-task-count))
    (task-lines (str "Failed tasks of this database in the last " failure-days " days, of every job and sync step, "
                     "newest first (up to " failed-task-count " of each task):")
                (task-history/database-failed-task-histories id failed-task-count (failed-since)))
    (auto-sync-lines)
    ["Each sync step has its own row. A `sync` row can say success while one of its steps failed."
     (str "A task keeps the log lines that Metabase code logged while it ran, and a sync operation also keeps those "
          "of its steps. So the ERROR and WARN lines of a `sync` row that says success can show a step that failed "
          "for one table or field. A sync also logs WARN lines when nothing failed, for example when it repairs the "
          "metadata of a field or when a table has too many fields. To read them, call read_task_logs with the task "
          "id. A task keeps only its newest lines. The row of a sync step can still have a line that its sync "
          "operation counts as not kept: find the step with task_history, entity_type database and entity_id " id
          ", since the start of the sync operation. If the task ran recently on this node, read_logs can still have "
          "the line too.")
     (str "A task does not keep the lines that Java libraries log directly, such as a JDBC driver or the connection "
          "pool. So a row with no counts does not show that there was no error: read_logs can have such a line for a "
          "recent run on this node.")
     "A scheduled sync that cannot connect writes no row at all. So no failed rows does not show that sync works."])))

(defrecord DatabaseStatusTool []
  tools/Tool
  (declaration [_]
    {:name        "database_status"
     :description (str "Read one database of this instance: its engine, its connection details that are not secret "
                       "(host, port, database name, user, auth method, SSL, the names of the certificates that are "
                       "set, SSH tunnel, schema filter, the hosts of a connection string), the initial sync "
                       "status, and its newest sync and scan tasks with the error of each failed task. Call this "
                       "before you ask the admin for any of these.")
     :scope       doctor.common/agent-doctor-read
     :args        database-id-arg})
  (handle [_ {:keys [database_id]} _ctx]
    (doctor.common/tool-output (database-status (doctor.common/database database_id)))))

(def database-status-tool
  "The `database_status` tool."
  (->DatabaseStatusTool))

;;; -------------------------------------------- check_database_connection --------------------------------------------

(defn- exception-chain
  "Each exception of the chain of `e`, outermost first, as its class name and its message. An `ExceptionInfo` shows
  only its message, because its class name tells nothing. The exceptions whose message is in `skip` are left out."
  [^Throwable e skip]
  (->> (u/full-exception-chain e)
       (remove #(some-> (ex-message %) skip))
       (map (fn [^Throwable ex]
              (let [message (ex-message ex)]
                (cond
                  (instance? clojure.lang.ExceptionInfo ex) message
                  message                                   (str (.getSimpleName (class ex)) ": " message)
                  :else                                     (.getSimpleName (class ex))))))
       (remove str/blank?)
       distinct))

(def ^:private min-root-cause-length
  "The characters that the error of a failed connection test reserves for the innermost exception."
  150)

(defn- connection-error-text
  "The message of the driver and the exception `chain` (outermost first) of a failed connection test, as one line of
  at most [[doctor.common/max-error-length]] characters. The innermost exception is usually the cause, so it has
  [[min-root-cause-length]] characters reserved, and it also gets the room that the rest leaves. The message is
  shortened on its own, so that a long one does not push out the label of the exceptions."
  [message chain]
  (if-let [root (last chain)]
    (let [label      "Exceptions, outermost first:"
          exceptions (str/join " " (cons label (map #(str % " <-") (butlast chain))))
          ;; The room for the message and the exceptions, without the two spaces between the three parts.
          room       (- doctor.common/max-error-length 2
                        (min min-root-cause-length (count (doctor.common/error-text root))))
          ;; The 3 characters are the `...` of shortened exceptions, so that the cut is after the label.
          message    (doctor.common/error-text message (- room (count label) 3))
          exceptions (doctor.common/error-text exceptions (- room (count message)))]
      (doctor.common/error-text (str/join " " [message exceptions root])))
    (doctor.common/error-text message)))

(defn- connection-error
  "The error text of a connection test of `db` with its stored details, or nil when Metabase connects. It is the test
  that a scheduled sync runs. A stub database has placeholder details, so it is not tested and the text says so. With
  `:throw-exceptions`, the test returns true or throws. A failure can have no message, for example when the driver
  throws an exception with no message.

  The text is the message of the driver, then the exception chain, as [[connection-error-text]] makes it. The message
  of a driver is for a person who edits the connection form, and it can hide the cause: the chain has it, for example
  an `UnknownHostException`."
  [{:keys [engine details is_stub] :as db}]
  (if is_stub
    "it has placeholder connection details. Replace them with real connection details."
    ;; A scheduled sync tests an H2 or SQLite database too, so this test does the same.
    (binding [driver.settings/*allow-testing-h2-connections*     true
              driver.settings/*allow-testing-sqlite-connections* true]
      (try
        (driver.u/with-database-log-context db
          (driver.u/can-connect-with-details? (keyword engine) details :throw-exceptions))
        nil
        (catch Throwable e
          (let [message (or (:message (ex-data e)) (ex-message e))]
            (connection-error-text (or message "the driver gave no error message.")
                                   (exception-chain e #{message}))))))))

(defrecord CheckDatabaseConnectionTool []
  tools/Tool
  (declaration [_]
    {:name        "check_database_connection"
     :description (str "Test now whether Metabase connects to one database with its stored connection details, as a "
                       "sync does. It opens a connection and changes nothing. It gives the error if the test fails. "
                       "Call it again after the admin changes something.")
     :scope       doctor.common/agent-doctor-read
     :args        database-id-arg})
  (handle [_ {:keys [database_id]} _ctx]
    (let [db (doctor.common/database database_id)]
      (doctor.common/tool-output
       (if-let [error (connection-error db)]
         (str "Metabase cannot connect to " (doctor.common/database-label db) ": " error)
         (str "Metabase connects to " (doctor.common/database-label db) "."))))))

(def check-database-connection-tool
  "The `check_database_connection` tool."
  (->CheckDatabaseConnectionTool))

;;; ------------------------------------------------ database_overview ------------------------------------------------

(def ^:private max-overview-databases
  "The most databases that `database_overview` lists. It lists the databases with failed tasks first. A database that
  cannot connect has no failed task, so on a large instance it can be past the limit: the `name` filter finds it."
  50)

(defn- failed-count
  "How many tasks of the database with `summary` failed in the last [[failure-days]] days."
  [summary]
  (:failed_count summary 0))

(defn- overview-line
  "One database of `database_overview` as text: its engine, initial sync, sync schedule, newest successful sync and
  recent failed tasks."
  [{:keys [engine initial_sync_status metadata_sync_schedule is_sample is_stub] :as db}
   {:keys [last_sync_ended_at newest_failed_at] :as summary}]
  (str "- " (doctor.common/database-label db) ", " (name engine)
       (when is_sample ", the Sample Database")
       (when is_stub ", placeholder connection details")
       ": initial sync " (or initial_sync_status "unknown")
       (if (scheduled-sync-disabled? db)
         ", scheduled sync and analyze disabled"
         (str ", sync schedule `" (or metadata_sync_schedule "unknown") "`"))
       ", newest successful sync ended " (doctor.common/format-time last_sync_ended_at)
       (if (pos? (failed-count summary))
         (str ", " (failed-count summary) " failed tasks in the last " failure-days " days, newest started "
              (doctor.common/format-time newest_failed_at))
         (str ", no failed tasks in the last " failure-days " days"))))

(defn- database-overview
  "Every database of this instance whose name contains `name-filter` (any database when it is nil, case is ignored),
  with its sync state and its failed tasks of the last [[failure-days]] days, the databases with failed tasks first,
  as text for the model."
  [name-filter]
  (let [dbs       (cond->> (warehouses/non-audit-non-destination-databases)
                    name-filter (filter #(str/includes? (u/lower-case-en (:name %)) (u/lower-case-en name-filter))))
        summaries (task-history/sync-summaries-for-databases
                   (map :id dbs) "sync" (failed-since))
        failing?  #(pos? (failed-count (get summaries (:id %))))
        ;; `sort-by` is stable, so each group keeps the order by name.
        listed    (take max-overview-databases (sort-by (complement failing?) dbs))]
    (str/join
     "\n"
     (concat
      [(str "Databases of this instance" (when name-filter " whose name contains the `name` of the call")
            " (" (count dbs) "; destination databases of database routing are not listed),"
            " the databases with failed tasks first:")]
      (or (seq (for [db listed] (overview-line db (get summaries (:id db)))))
          ["- none"])
      (when (> (count dbs) max-overview-databases)
        [(str "(" (- (count dbs) max-overview-databases) " more databases are not listed. To find one of them, call "
              "database_overview again with a part of its name as `name`.)")])
      (auto-sync-lines)
      ["The sync schedule is a Quartz cron expression in the time zone of the Metabase server."
       (str "A scheduled sync that cannot connect writes no task. So a newest successful sync that is much older than "
            "the sync schedule can show a failure that has no failed task.")
       "Call database_status for the connection details and the errors of one database."]))))

(def ^:private overview-args
  [:map {:closed true}
   [:name {:optional true}
    [:maybe [:string {:min         1
                      :description "Only list the databases whose name contains this text. Case is ignored."}]]]])

(defrecord DatabaseOverviewTool []
  tools/Tool
  (declaration [_]
    {:name        "database_overview"
     :description (str "List every database of this instance with its engine, initial sync status, sync schedule, "
                       "when its newest successful sync ended and how many of its tasks failed in the last "
                       failure-days " days. Call this when you do not know which database the admin "
                       "means, or to find which databases have problems.")
     :scope       doctor.common/agent-doctor-read
     :args        overview-args})
  (handle [_ args _ctx]
    (doctor.common/tool-output (database-overview (:name args)))))

(def database-overview-tool
  "The `database_overview` tool."
  (->DatabaseOverviewTool))
