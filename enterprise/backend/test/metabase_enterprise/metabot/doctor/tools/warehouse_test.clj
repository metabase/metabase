(ns metabase-enterprise.metabot.doctor.tools.warehouse-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer :all]
   [java-time.api :as t]
   [metabase-enterprise.metabot.doctor.tools.warehouse :as doctor.warehouse]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.error :as tools.error]
   [metabase.test :as mt]
   [metabase.warehouses.models.database :as database]
   [toucan2.core :as t2])
  (:import
   (org.apache.logging.log4j ThreadContext)))

(set! *warn-on-reflection* true)

(defn- run-tool
  "The output of `tool` for a superuser: with no arguments, for the database with `database-id`, or with the
  arguments map `args`."
  ([tool]
   (run-tool tool {}))
  ([tool database-id-or-args]
   (mt/with-current-user (mt/user->id :crowberto)
     (:output (tools.core/handle tool
                                 (if (map? database-id-or-args)
                                   database-id-or-args
                                   {:database_id database-id-or-args})
                                 nil)))))

(def ^:private postgres-details
  {:host                    "warehouse.example.com"
   :port                    5432
   :dbname                  "analytics"
   :user                    "metabase_reader"
   :password                "hunter2-password"
   :ssl                     true
   :tunnel-enabled          true
   :tunnel-host             "bastion.example.com"
   :tunnel-port             22
   :tunnel-user             "tunnel_user"
   :tunnel-private-key      "-----BEGIN OPENSSH PRIVATE KEY-----secret-key"
   :tunnel-pass             "tunnel-secret"
   :additional-options      "password=hidden-in-options"
   :schema-filters-type     "inclusion"
   :schema-filters-patterns "public,sales"})

(deftest database-status-test
  (mt/with-temp [:model/Database    {db-id :id} {:name                "Warehouse"
                                                 :engine              :postgres
                                                 :details             postgres-details
                                                 :initial_sync_status "complete"}
                 :model/TaskHistory _           {:db_id        db-id
                                                 :task         "sync-fields"
                                                 :status       :failed
                                                 :task_details {:status  :failed
                                                                :message "ERROR: permission denied for schema sales"}}
                 :model/TaskHistory _           {:db_id db-id :task "sync" :status :success}]
    (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
      (testing "the engine and the non-secret connection details"
        (is (str/includes? out (str "Database: Warehouse (id " db-id ")")))
        (is (str/includes? out "Engine: postgres"))
        (doseq [line ["- host: warehouse.example.com" "- port: 5432" "- dbname: analytics" "- user: metabase_reader"
                      "- ssl: true" "- tunnel-enabled: true" "- tunnel-host: bastion.example.com"
                      "- tunnel-port: 22" "- tunnel-user: tunnel_user" "- schema-filters-type: inclusion"
                      "- schema-filters-patterns: public,sales"]]
          (is (str/includes? out line))))
      (testing "no secret, also none that the driver does not mark as sensitive"
        (doseq [secret ["hunter2-password" "secret-key" "tunnel-secret" "hidden-in-options"]]
          (is (not (str/includes? out secret)))))
      (testing "the initial sync status"
        (is (str/includes? out "Initial sync: complete")))
      (testing "the newest tasks and the error of a failed task"
        (is (re-find #"(?m)^- sync: success, started " out))
        (is (re-find #"(?m)^- sync-fields: failed, started .*: ERROR: permission denied for schema sales$" out))))))

(deftest database-status-shows-sync-operations-test
  (testing "step rows and the rows of other jobs do not push the newest sync operation out of the list"
    (let [t0 (t/instant #t "2026-12-01T00:00:00Z")]
      (mt/with-temp [:model/Database    {db-id :id} {:engine :h2 :details {:db "mem:doctor-ops"}}
                     :model/TaskHistory _           {:db_id db-id :task "sync" :status :success
                                                     :started_at t0 :ended_at t0}]
        (mt/with-model-cleanup [:model/TaskHistory]
          (t2/insert! :model/TaskHistory
                      (for [i    (range 20)
                            :let [time (t/plus t0 (t/hours (inc i)))]
                            task ["persist-refresh" "sync-fields"]]
                        {:db_id db-id :task task :status :success :started_at time :ended_at time}))
          (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
            (is (re-find #"(?m)^- sync: success, started 2026-12-01T00:00Z" out))
            (is (not (str/includes? out "persist-refresh")))
            (is (not (str/includes? out "sync-fields: success")))))))))

(deftest database-status-multi-line-error-test
  (testing "a multi-line error stays on the line of its task"
    (mt/with-temp [:model/Database    {db-id :id} {:engine :h2 :details {:db "mem:doctor-errors"}}
                   :model/TaskHistory _           {:db_id        db-id
                                                   :task         "sync-tables"
                                                   :status       :failed
                                                   :task_details {:message (str "ERROR: relation \"x\" does not exist\n"
                                                                                "  Hint: check it")}}]
      (is (re-find #"(?m)^- sync-tables: failed, started .*: ERROR: relation \"x\" does not exist Hint: check it$"
                   (run-tool doctor.warehouse/database-status-tool db-id))))))

(deftest database-status-task-error-fallback-test
  (mt/with-temp [:model/Database    {db-id :id} {:engine :h2 :details {:db "mem:doctor-fallback"}}
                 :model/TaskHistory _           {:db_id        db-id
                                                 :task         "sync-tables"
                                                 :status       :failed
                                                 :task_details {:exception "class java.net.UnknownHostException"}}
                 :model/TaskHistory _           {:db_id        db-id
                                                 :task         "sync-fields"
                                                 :status       :failed
                                                 :task_details {}}]
    (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
      (testing "a failed task with no message shows the class of its exception"
        (is (re-find #"(?m)^- sync-tables: failed, started .*: class java\.net\.UnknownHostException$" out)))
      (testing "a failed task with no message and no exception says that it has no error message"
        (is (re-find #"(?m)^- sync-fields: failed, started .*: no error message$" out))))))

(deftest database-status-failed-tasks-of-every-job-test
  (testing "a job that fails often does not push the failure of another task out, and its error entries are shown"
    (let [now (t/offset-date-time)]
      (mt/with-temp [:model/Database    {db-id :id} {:engine :h2 :details {:db "mem:doctor-refresh"}}
                     :model/TaskHistory _           {:db_id        db-id
                                                     :task         "sync-fields"
                                                     :status       :failed
                                                     :started_at   (t/minus now (t/days 2))
                                                     :ended_at     (t/minus now (t/days 2))
                                                     :task_details {:message
                                                                    "ERROR: permission denied for table orders"}}]
        (mt/with-model-cleanup [:model/TaskHistory]
          (t2/insert! :model/TaskHistory
                      (for [hours (range 1 8)]
                        {:db_id        db-id
                         :task         "persist-refresh"
                         :status       :failed
                         :started_at   (t/minus now (t/hours hours))
                         :ended_at     (t/minus now (t/hours hours))
                         :task_details {:success       0
                                        :error         1
                                        :error-details [{:persisted-info-id 1
                                                         :error             "permission denied for schema cache"}]}}))
          (t2/insert! :model/TaskHistory {:db_id        db-id
                                          :task         "sync-tables"
                                          :status       :failed
                                          :started_at   (t/minus now (t/days 30))
                                          :ended_at     (t/minus now (t/days 30))
                                          :task_details {:message "an old failure"}})
          (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
            (is (str/includes? out "Failed tasks of this database in the last 7 days"))
            (is (not (str/includes? out "an old failure")))
            (is (re-find #"(?m)^- sync-fields: failed, .*: ERROR: permission denied for table orders$" out))
            (is (= 5 (count (re-seq #"(?m)^- persist-refresh: failed, .*permission denied for schema cache" out))))
            (is (not (str/includes? out "\"success\"")))))))))

(defn- task-log
  "A log line of a task history row at `level`."
  [level msg]
  {:level level :timestamp "2026-01-01T00:00:00Z" :fqns "metabase.sync" :msg msg})

(deftest database-status-log-counts-test
  (mt/with-temp [:model/Database    {db-id :id}    {:engine :h2 :details {:db "mem:doctor-log-counts"}}
                 :model/TaskHistory {sync-id :id}  {:db_id  db-id
                                                    :task   "sync"
                                                    :status :success
                                                    :logs   [(assoc (task-log :info "[truncated] 7 messages")
                                                                    :trunc {:levels {:warn 2 :info 5}})
                                                             (task-log :warn "Error syncing Fields for orders")
                                                             (task-log :error "could not read a table")
                                                             (task-log :fatal "the sync stopped")
                                                             (task-log :info "done")]}
                 :model/TaskHistory {quiet-id :id} {:db_id  db-id
                                                    :task   "analyze"
                                                    :status :success
                                                    :logs   [(task-log :info "done")]}
                 :model/TaskHistory {dropped-id :id} {:db_id  db-id
                                                      :task   "field values scanning"
                                                      :status :success
                                                      :logs   [(assoc (task-log :info "[truncated] 9 messages")
                                                                      :trunc {:levels {:fatal 1 :error 1 :warn 4 :info 3}})
                                                               (task-log :info "done")]}
                 :model/TaskHistory {step-id :id}  {:db_id        db-id
                                                    :task         "sync-fields"
                                                    :status       :failed
                                                    :task_details {:message "could not sync the fields"}
                                                    :logs         [(task-log :warn "Error syncing Fields for orders")]}]
    (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
      (testing "a row shows its task id and the counts of its ERROR and WARN lines; FATAL counts as ERROR"
        (testing "a count includes the older lines that the row did not keep, and tells how many they are"
          (is (re-find (re-pattern (str "(?m)^- sync: success, .*, task " sync-id
                                        ", log lines: 2 ERROR, 3 WARN \\(2 of them not kept\\)$"))
                       out))))
      (testing "a row that kept none of its ERROR and WARN lines still shows their counts"
        (is (re-find (re-pattern (str "(?m)^- field values scanning: success, .*, task " dropped-id
                                      ", log lines: 2 ERROR \\(2 of them not kept\\), 4 WARN \\(4 of them not kept\\)$"))
                     out)))
      (testing "a row of the failed tasks list shows its task id and its counts too"
        (is (re-find (re-pattern (str "(?m)^- sync-fields: failed, .*, task " step-id
                                      ", log lines: 1 WARN: could not sync the fields$"))
                     out)))
      (testing "a row with no ERROR or WARN line shows only its task id"
        (is (re-find (re-pattern (str "(?m)^- analyze: success, .*, task " quiet-id "$")) out)))
      (testing "it tells how to read the lines"
        (is (str/includes? out "call read_task_logs with the task id"))
        (is (str/includes? out (str "find the step with task_history, entity_type database and entity_id " db-id
                                    ",")))))))

(deftest auto-sync-off-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details {:db "mem:doctor-auto-sync"}}]
    (testing "when scheduled syncs are off, both tools say so"
      (mt/with-temporary-setting-values [disable-auto-sync true]
        (doseq [out [(run-tool doctor.warehouse/database-status-tool db-id)
                     (run-tool doctor.warehouse/database-overview-tool)]]
          (is (str/includes? out "Scheduled syncs and scans are off on this instance")))))
    (testing "when they are on, no line says anything about it"
      (mt/with-temporary-setting-values [disable-auto-sync false]
        (doseq [out [(run-tool doctor.warehouse/database-status-tool db-id)
                     (run-tool doctor.warehouse/database-overview-tool)]]
          (is (not (str/includes? out "disable-auto-sync"))))))))

(deftest database-status-scheduled-sync-disabled-test
  (mt/with-temp [:model/Database {disabled-id :id} {:name     "Doctor Sync Disabled"
                                                    :engine   :h2
                                                    :details  {:db "mem:doctor-sync-disabled"}
                                                    :settings {:database-enable-scheduled-sync false}}
                 :model/Database {enabled-id :id}  {:name    "Doctor Sync Enabled"
                                                    :engine  :h2
                                                    :details {:db "mem:doctor-sync-enabled"}}]
    (testing "database_status reports when scheduled sync and analyze is disabled"
      (is (str/includes? (run-tool doctor.warehouse/database-status-tool disabled-id)
                         "Scheduled sync and analyze is disabled for this database"))
      (is (not (str/includes? (run-tool doctor.warehouse/database-status-tool enabled-id)
                              "Scheduled sync and analyze is disabled"))))
    (testing "database_overview shows disabled instead of a cron schedule"
      (let [disabled-out (run-tool doctor.warehouse/database-overview-tool {:name "Doctor Sync Disabled"})
            enabled-out  (run-tool doctor.warehouse/database-overview-tool {:name "Doctor Sync Enabled"})]
        (is (str/includes? disabled-out "scheduled sync and analyze disabled"))
        (is (not (str/includes? disabled-out "sync schedule `")))
        (is (str/includes? enabled-out "sync schedule `"))
        (is (not (str/includes? enabled-out "scheduled sync and analyze disabled")))))))

(deftest database-status-engine-specific-details-test
  (testing "the connection details that name the target on Oracle, Athena and Databricks are shown"
    (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                :details {:db             "mem:doctor-keys"
                                                          :service-name   "ORCLPDB1"
                                                          :region         "eu-west-1"
                                                          :s3_staging_dir "s3://bucket/staging"
                                                          :http-path      "/sql/1.0/warehouses/abc"
                                                          :secret_key     "athena-secret"}}]
      (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
        (doseq [line ["- service-name: ORCLPDB1" "- region: eu-west-1" "- s3_staging_dir: s3://bucket/staging"
                      "- http-path: /sql/1.0/warehouses/abc"]]
          (is (str/includes? out line)))
        (is (not (str/includes? out "athena-secret")))))))

(deftest database-status-without-tasks-test
  (mt/with-temp [:model/Database {db-id :id} {:engine :h2 :details {:db "mem:doctor-none"}}]
    (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
      (is (str/includes? out "- db: mem:doctor-none"))
      (is (re-find #"Failed tasks of this database[^\n]*\n- none" out))
      (is (str/includes? out "no failed rows does not show that sync works")))))

(deftest database-status-h2-credentials-test
  (testing "the USER and PASSWORD options of an H2 connection string are not shown, whatever their case"
    (mt/with-temp [:model/Database {db-id :id} {:engine  :h2
                                                :details {:db (str "file:/data/h2;user=sa;IFEXISTS=TRUE;"
                                                                   "PASSWORD=h2-secret")}}]
      (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
        (is (str/includes? out "- db: file:/data/h2;IFEXISTS=TRUE"))
        (is (not (str/includes? out "h2-secret")))
        (is (not (re-find #"(?i)user=sa" out)))))))

(deftest database-status-destination-database-test
  (testing "a destination database of database routing is found"
    (mt/with-temp [:model/Database {db-id :id} {:name "secret-destination" :router_database_id (mt/id)}]
      (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
        (is (str/includes? out (str "Database: a destination database of database routing (id " db-id
                                    ", router database id " (mt/id) ")")))
        (testing "named only by its id, because its name can be the value of a login attribute"
          (is (not (str/includes? out "secret-destination"))))))))

(deftest database-overview-limit-and-name-test
  (mt/with-temp [:model/Database {db-id :id} {:name "Doctor Unusual Warehouse" :engine :h2 :details {:db "mem:u"}}]
    (with-redefs-fn {#'doctor.warehouse/max-overview-databases 1}
      (fn []
        (testing "past the limit, the overview says how many databases it leaves out and how to find one"
          (let [out (run-tool doctor.warehouse/database-overview-tool)]
            (is (re-find #"\(\d+ more databases are not listed\." out))
            (is (str/includes? out "To find one of them, call database_overview again with a part of its name"))))
        (testing "the name filter finds a database past the limit, case ignored"
          (let [out (run-tool doctor.warehouse/database-overview-tool {:name "unusual WAREHOUSE"})]
            (is (str/includes? out "whose name contains the `name` of the call (1;"))
            (is (str/includes? out (str "- Doctor Unusual Warehouse (id " db-id ")")))
            (is (not (str/includes? out "more databases are not listed")))))))))

(deftest database-tools-unknown-database-test
  (testing "a missing database is the declared not-found tool error"
    (doseq [tool [doctor.warehouse/database-status-tool doctor.warehouse/check-database-connection-tool]]
      (is (=? {:class :recoverable
               :code  :metabase.metabot.tools.recoverable.common/not-found
               :data  {:kind :database :id Integer/MAX_VALUE}}
              (tools.error/classify
               (is (thrown? clojure.lang.ExceptionInfo (run-tool tool Integer/MAX_VALUE)))))))))

(deftest database-overview-test
  (let [now (t/offset-date-time)]
    (mt/with-temp [:model/Database    {ok-id :id}     {:name "Doctor A healthy" :engine :h2 :details {:db "mem:a"}
                                                       :initial_sync_status "complete"}
                   :model/Database    {broken-id :id} {:name "Doctor Z broken" :engine :h2 :details {:db "mem:z"}}
                   :model/Database    {dest-id :id}   {:name "Doctor routed" :router_database_id (mt/id)}
                   :model/TaskHistory _               {:db_id ok-id :task "sync" :status :success
                                                       :started_at (t/minus now (t/minutes 5)) :ended_at now}
                   :model/TaskHistory _               {:db_id broken-id :task "sync-fields" :status :failed
                                                       :started_at (t/minus now (t/hours 1)) :ended_at now}
                   :model/TaskHistory _               {:db_id broken-id :task "sync-tables" :status :failed
                                                       :started_at (t/minus now (t/days 1)) :ended_at now}
                   :model/TaskHistory _               {:db_id broken-id :task "sync-tables" :status :failed
                                                       :started_at (t/minus now (t/days 30)) :ended_at now}]
      (let [out       (run-tool doctor.warehouse/database-overview-tool)
            line      (fn [id] (some #(when (str/includes? % (str "(id " id ")")) %) (str/split-lines out)))
            position  (fn [id] (str/index-of out (str "(id " id ")")))]
        (testing "a database with failed tasks in the last 7 days, and how many"
          (is (re-find #"2 failed tasks in the last 7 days, newest started " (line broken-id)))
          (is (str/includes? (line broken-id) "newest successful sync ended not yet")))
        (testing "a healthy database with its sync schedule and its newest successful sync"
          (is (str/includes? (line ok-id) "initial sync complete"))
          ;; The Database model picks a random minute for the schedule, so only its shape is checked.
          (is (re-find #"sync schedule `[0-9]+ [0-9]+ \* \* \* \? \*`" (line ok-id)))
          (is (str/includes? (line ok-id) "no failed tasks in the last 7 days"))
          (is (not (str/includes? (line ok-id) "newest successful sync ended not yet"))))
        (testing "databases with failed tasks come first"
          (is (< (position broken-id) (position ok-id))))
        (testing "destination databases of database routing are not listed"
          (is (nil? (position dest-id))))))))

(defn- connection-error-of
  "The error that `check_database_connection` gives when the driver fails with `message` and `cause`."
  [message cause]
  (mt/with-temp [:model/Database {db-id :id} {:name "Remote" :engine :h2 :details {:db "mem:remote"}}]
    ;; The shape that `can-connect-with-details?` throws: the message of the driver, with the original cause.
    (mt/with-dynamic-fn-redefs [driver.u/can-connect-with-details? (fn [& _]
                                                                     (throw (ex-info message {:message message} cause)))]
      (let [out    (run-tool doctor.warehouse/check-database-connection-tool db-id)
            prefix (str "Metabase cannot connect to Remote (id " db-id "): ")]
        (is (str/starts-with? out prefix))
        (subs out (count prefix))))))

(deftest check-database-connection-test
  (testing "the test database connects"
    (is (= (str "Metabase connects to " (:name (mt/db)) " (id " (mt/id) ").")
           (run-tool doctor.warehouse/check-database-connection-tool (mt/id)))))
  (testing "a database whose file does not exist does not connect, and the tool gives the error"
    (mt/with-temp [:model/Database {db-id :id} {:name    "Broken"
                                                :engine  :h2
                                                :details {:db "file:/doctor-test/does/not/exist;IFEXISTS=TRUE"}}]
      (is (str/starts-with? (run-tool doctor.warehouse/check-database-connection-tool db-id)
                            (str "Metabase cannot connect to Broken (id " db-id "): ")))))
  (testing "a driver exception with no message is a failure, not a success"
    (mt/with-temp [:model/Database {db-id :id} {:name "Silent" :engine :h2 :details {:db "mem:silent"}}]
      (mt/with-dynamic-fn-redefs [driver.u/can-connect-with-details? (fn [& _] (throw (NullPointerException.)))]
        (is (= (str "Metabase cannot connect to Silent (id " db-id "): the driver gave no error message. "
                    "Exceptions, outermost first: NullPointerException")
               (run-tool doctor.warehouse/check-database-connection-tool db-id))))))
  (testing "after the message of the driver come the exceptions of the chain, which can show the cause"
    (doseq [[desc message cause expected]
            [["a password that the database refuses"
              "Looks like your Password is incorrect."
              (java.sql.SQLException. "FATAL: password authentication failed for user \"metabase\"")
              "SQLException: FATAL: password authentication failed for user \"metabase\""]
             ["a host that does not resolve, where the driver repeats its own message"
              "The connection attempt failed."
              (java.sql.SQLException. "The connection attempt failed."
                                      (java.net.UnknownHostException. "warehouse.example.invalid"))
              "UnknownHostException: warehouse.example.invalid"]]]
      (testing desc
        (is (= (str message " Exceptions, outermost first: " expected)
               (connection-error-of message cause))))))
  (testing "a stub database is not tested"
    (mt/with-temp [:model/Database {db-id :id} {:name "Stub" :engine :h2 :details {:db "mem:stub"} :is_stub true}]
      (is (str/includes? (run-tool doctor.warehouse/check-database-connection-tool db-id)
                         "placeholder connection details")))))

(deftest check-database-connection-long-error-test
  (testing "a long error keeps its innermost exception, which is usually the cause, and shortens the outer ones"
    (let [pkix  (str "PKIX path building failed: " (apply str (repeat 200 "x")))
          error (connection-error-of
                 "SSL error."
                 (javax.net.ssl.SSLHandshakeException.
                  pkix
                  (java.security.cert.CertificateException.
                   (str "nested " pkix)
                   (java.security.cert.CertPathValidatorException. "unable to find valid certification path"))))]
      (is (str/starts-with? error "SSL error. Exceptions, outermost first: SSLHandshakeException: PKIX"))
      (is (str/ends-with? error "... CertPathValidatorException: unable to find valid certification path"))
      (is (= 500 (count error)))))
  (testing "the innermost exception uses the room that the rest of the line leaves"
    (let [root (str "{\"error\": \"" (apply str (repeat 300 "x")) "\"}")]
      (is (= (str "Access denied. Exceptions, outermost first: IOException: " root)
             (connection-error-of "Access denied." (java.io.IOException. root))))))
  (testing "a long message of the driver keeps the label of the exceptions and the innermost exception"
    (let [error (connection-error-of
                 (apply str (repeat 600 "m"))
                 (java.sql.SQLException. "the outer exception"
                                         (java.net.UnknownHostException. "warehouse.example.invalid")))]
      (is (str/ends-with? error (str "m... Exceptions, outermost first:... "
                                     "UnknownHostException: warehouse.example.invalid")))
      (is (= 500 (count error)))))
  (testing "when every part is long, the innermost exception keeps its 150 characters"
    (let [long-text #(apply str (repeat 600 %))
          error     (connection-error-of
                     (long-text "m")
                     (java.sql.SQLException. ^String (long-text "o") (java.io.IOException. ^String (long-text "r"))))]
      (is (re-find #"m\.\.\. Exceptions, outermost first:\.\.\. IOException: r{134}\.\.\.$" error))
      (is (= 500 (count error))))))

(deftest check-database-connection-log-context-test
  (testing "the connection test runs with the database in the log context"
    (mt/with-temp [:model/Database {db-id :id} {:name "Remote" :engine :h2 :details {:db "mem:remote"}}]
      (let [seen (atom nil)]
        (mt/with-dynamic-fn-redefs [driver.u/can-connect-with-details?
                                    (fn [& _]
                                      (reset! seen (select-keys (ThreadContext/getImmutableContext)
                                                                ["mb-db-id" "mb-db-name"]))
                                      true)]
          (run-tool doctor.warehouse/check-database-connection-tool db-id))
        (is (= {"mb-db-id" (str db-id), "mb-db-name" "Remote"} @seen))))))

(deftest database-status-auth-and-ssl-keys-test
  (testing "the auth and SSL keys are shown, and the auth provider, which the model reads as a keyword, as its name"
    (mt/with-temp [:model/Database {db-id :id} {:engine  :postgres
                                                :details {:host                "warehouse.example.com"
                                                          :use-conn-uri        false
                                                          :use-auth-provider   true
                                                          :auth-provider       "aws-iam"
                                                          :auth-mode           "service-principal"
                                                          :kerberos            true
                                                          :ssl                 true
                                                          :ssl-use-client-auth true
                                                          :ssl-use-keystore    true
                                                          :ssl-use-truststore  false}}]
      (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
        (doseq [line ["- use-conn-uri: false" "- use-auth-provider: true" "- auth-provider: aws-iam"
                      "- auth-mode: service-principal" "- kerberos: true" "- ssl: true"
                      "- ssl-use-client-auth: true" "- ssl-use-keystore: true" "- ssl-use-truststore: false"]]
          (is (str/includes? out line) line))))))

(def ^:private certificate-line-prefix "Certificates and key stores that are set (names only): ")

(defn- certificate-line
  "The certificate line of the `database_status` output of a database with `details`, or nil when it has none."
  [details]
  (mt/with-temp [:model/Database {db-id :id} {:engine :postgres :details details}]
    (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
      (testing "no certificate or key content"
        (doseq [secret ["CERTIFICATE-CONTENT" "PRIVATE-KEY-CONTENT"]]
          (is (not (str/includes? out secret)))))
      (some #(when (str/starts-with? % certificate-line-prefix) %) (str/split-lines out)))))

(deftest database-status-certificate-names-test
  (testing "the names of the certificates that are set, as the id of a stored Secret or as plain text, and never a
           private key"
    (is (= (str certificate-line-prefix "ssl-root-cert, ssl-client-cert, ssl-cert, ssl-keystore, ssl-truststore")
           (certificate-line {:host               "warehouse.example.com"
                              :ssl                true
                              :ssl-root-cert-id   1
                              :ssl-client-cert-id 2
                              :ssl-cert           "CERTIFICATE-CONTENT"
                              :ssl-keystore-id    3
                              :ssl-truststore-id  4
                              :ssl-key-id         5
                              :client-ssl-key     "PRIVATE-KEY-CONTENT"
                              :private-key-id     6
                              :ad-client-key-id   7}))))
  (testing "a certificate that is set shows also when SSL is off"
    (is (= (str certificate-line-prefix "ssl-root-cert")
           (certificate-line {:host "warehouse.example.com" :ssl false :ssl-root-cert-id 1}))))
  (testing "with SSL or a certificate check on and no certificate set, the line says none"
    (doseq [k [:ssl :ssl-use-client-auth :ssl-use-keystore :ssl-use-truststore]]
      (is (= (str certificate-line-prefix "none")
             (certificate-line {:host "warehouse.example.com" k true}))
          (str k))))
  (testing "a flag stored as the string \"true\" is on, as the Presto driver reads it; the string \"false\" is off"
    (doseq [v ["true" "TRUE"]]
      (is (= (str certificate-line-prefix "none")
             (certificate-line {:host "warehouse.example.com" :ssl-use-keystore v}))
          v))
    (is (nil? (certificate-line {:host "warehouse.example.com" :ssl-use-truststore "false"}))))
  (testing "the model removes the value of a secret when it reads it, so a value with no stored Secret is not set"
    (is (= (str certificate-line-prefix "none")
           (certificate-line {:host "warehouse.example.com" :ssl true :ssl-root-cert-value "CERTIFICATE-CONTENT"}))))
  (testing "with SSL off and no certificate set, there is no line; a blank value is not set, and a private key alone
           does not count"
    (is (nil? (certificate-line {:host "warehouse.example.com" :ssl false :ssl-cert "" :ssl-key-id 5})))))

(deftest database-status-certificate-of-a-created-database-test
  (testing "a certificate that the Database write function stores as a Secret shows by its name, and not its content"
    (mt/with-model-cleanup [:model/Database :model/Secret]
      (let [[{db-id :id}] (database/create-databases!
                           [{:name    "Doctor certificate"
                             :engine  :postgres
                             :details {:host                "warehouse.example.com"
                                       :ssl                 true
                                       :ssl-mode            "verify-full"
                                       :ssl-root-cert-value "CERTIFICATE-CONTENT"}}])
            out           (run-tool doctor.warehouse/database-status-tool db-id)]
        (is (str/includes? out (str certificate-line-prefix "ssl-root-cert")))
        (is (not (str/includes? out "CERTIFICATE-CONTENT")))))))

(deftest database-status-connection-string-hosts-test
  (let [conn-uri "mongodb://reader:hunter2-password@a.example.com,b.example.com/analytics"
        details  {:use-conn-uri true :conn-uri conn-uri :dbname "analytics"}]
    ;; The engine of the row is not H2, so the test shows that the tool asks the driver of the row for the hosts.
    (mt/with-temp [:model/Database {db-id :id}       {:engine :postgres :details details}
                   :model/Database {other-db-id :id} {:engine :h2 :details (assoc details :use-conn-uri false)}]
      (testing "with a connection string, the hosts that the driver reads from it, and no credentials"
        (let [calls (atom [])]
          (with-redefs [driver/connection-hosts (fn [engine details]
                                                  (swap! calls conj [engine (:conn-uri details)])
                                                  ["a.example.com" "b.example.com"])]
            (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
              (is (= [[:postgres conn-uri]] @calls))
              (is (str/includes? out "- use-conn-uri: true"))
              (is (str/includes? out "Hosts of the connection string: a.example.com, b.example.com"))
              (doseq [secret ["reader" "hunter2-password" "mongodb://"]]
                (is (not (str/includes? out secret)) secret))))))
      (testing "when the driver cannot read the hosts, the line says so"
        (with-redefs [driver/connection-hosts (fn [_ _] (throw (ex-info "cannot parse hunter2-password" {})))]
          (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
            (is (str/includes? out "Hosts of the connection string: Metabase could not read them"))
            (is (not (str/includes? out "hunter2-password"))))))
      (testing "without a connection string, no hosts line and no call"
        (let [calls (atom 0)]
          (with-redefs [driver/connection-hosts (fn [_ _] (swap! calls inc) ["a.example.com"])]
            (is (not (str/includes? (run-tool doctor.warehouse/database-status-tool other-db-id)
                                    "Hosts of the connection string")))
            (is (zero? @calls))))))))

(deftest database-status-connection-string-hides-form-values-test
  (testing "with a connection string, the form values that the connection string replaces are stale, so they are not
           shown, and there is no certificate line"
    (let [details {:use-conn-uri        true
                   :conn-uri            "mongodb://new.example.com/analytics"
                   :host                "old.example.com"
                   :port                27017
                   :dbname              "old-db"
                   :user                "old-user"
                   :ssl                 true
                   :ssl-use-client-auth true
                   :ssl-cert            "CERTIFICATE-CONTENT"
                   :tunnel-enabled      false}]
      (mt/with-temp [:model/Database {db-id :id}       {:engine :h2 :details details}
                     :model/Database {form-db-id :id} {:engine :h2 :details (assoc details :use-conn-uri false)}]
        (with-redefs [driver/connection-hosts (fn [_ _] ["new.example.com"])]
          (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
            (is (str/includes? out "- use-conn-uri: true"))
            (is (str/includes? out "- tunnel-enabled: false"))
            (is (str/includes? out "Hosts of the connection string: new.example.com"))
            (doseq [stale ["old.example.com" "27017" "old-user" "- ssl: " "- ssl-use-client-auth: "
                           certificate-line-prefix]]
              (is (not (str/includes? out stale)) stale))
            (testing "the form's database name stays, as the driver uses it in place of the one of the connection
                     string"
              (is (str/includes? out "- dbname: old-db"))
              (is (str/includes? out "The database name `dbname` is set, so the driver uses it"))))
          (testing "with the SSH tunnel on, the host and the port stay, as the driver opens the tunnel to them"
            (t2/update! :model/Database :id db-id {:details (assoc details :tunnel-enabled true)})
            (let [out (run-tool doctor.warehouse/database-status-tool db-id)]
              (doseq [line ["- host: old.example.com" "- port: 27017" "- tunnel-enabled: true"
                            "Hosts of the connection string: new.example.com"]]
                (is (str/includes? out line) line))
              (doseq [stale ["old-user" "- ssl: " "- ssl-use-client-auth: " certificate-line-prefix]]
                (is (not (str/includes? out stale)) stale))))
          (testing "with no database name in the form, no line about it"
            (t2/update! :model/Database :id db-id {:details (dissoc details :dbname)})
            (is (not (str/includes? (run-tool doctor.warehouse/database-status-tool db-id)
                                    "The database name `dbname`"))))
          (testing "with the form fields, the same values are shown"
            (let [out (run-tool doctor.warehouse/database-status-tool form-db-id)]
              (doseq [line ["- host: old.example.com" "- port: 27017" "- dbname: old-db" "- user: old-user"
                            "- ssl: true" "- ssl-use-client-auth: true" (str certificate-line-prefix "ssl-cert")]]
                (is (str/includes? out line) line)))))))))
