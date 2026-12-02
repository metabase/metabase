(ns metabase.cmd.copy
  "Shared lower-level implementation of the [[metabase.cmd.dump-to-h2/dump-to-h2!]]
  and [[metabase.cmd.load-from-h2/load-from-h2!]] commands. The [[copy!]] function implemented here supports loading
  data from an application database to any empty application database for all combinations of supported application
  database types."
  (:require
   [clojure.java.jdbc :as jdbc]
   [clojure.string :as str]
   [honey.sql :as sql]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.setup :as mdb.setup]
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.models.init]
   [metabase.models.resolution :as models.resolution]
   [metabase.util :as u]
   [metabase.util.i18n :refer [trs]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2])
  (:import
   (java.sql SQLException)))

(set! *warn-on-reflection* true)

(comment
  ;; need at least basic model dynamic resolution stuff loaded. This SHOULD already be loaded by [[metabase.core.init]]
  ;; but we'll include it here too for the benefit of tests.
  metabase.models.init/keep-me)

(defn- log-ok []
  (log/info (u/colorize 'green "[OK]")))

(defn- do-step [msg f]
  (log/info (str (u/colorize 'blue msg) " "))
  (try
    (f)
    (catch Throwable e
      (log/error (u/colorize 'red "[FAIL]\n"))
      (throw (ex-info (trs "ERROR {0}: {1}" msg (ex-message e))
                      {}
                      e))))
  (log-ok))

(defmacro ^:private step
  "Convenience for executing `body` with some extra logging."
  {:style/indent 1}
  [msg & body]
  `(do-step ~msg (fn [] ~@body)))

(def entities
  "Entities in the order they should be serialized/deserialized in `load-from-h2`. This is done so we make sure that
   we load instances of entities before others that might depend on them, e.g. `Databases` before `Tables` before
   `Fields`."
  (concat
   [:remote_sync_worktree
    :model/Channel
    :model/ChannelTemplate
    :model/Database
    :model/User
    :remote_sync_worktree_user
    :model/Setting
    :model/EmbeddingTheme
    :model/Table
    :model/MetadataSyncMergedHash
    :model/Field
    :model/FieldValues
    :model/FieldUserSettings
    :model/TableUserSettings
    :model/Segment
    :model/ModerationReview
    :model/Revision
    :model/ViewLog
    :model/Collection
    :model/CollectionPermissionGraphRevision
    :model/Dashboard
    :model/Card
    :model/CardBookmark
    :model/DashboardBookmark
    :model/DataPermissions
    :model/CollectionBookmark
    :model/BookmarkOrdering
    :model/DashboardCard
    :model/DashboardCardSeries
    :model/Pulse
    :model/PulseCard
    :model/PulseChannel
    :model/PulseChannelRecipient
    :model/PermissionsGroup
    :model/PermissionsGroupMembership
    :model/Permissions
    :model/PermissionsRevision
    :model/PersistedInfo
    :model/ApplicationPermissionsRevision
    :model/Dimension
    :model/NativeQuerySnippet
    :model/LoginHistory
    :model/Timeline
    :model/TimelineEvent
    :model/Secret
    :model/ParameterCard
    :model/Action
    :model/ImplicitAction
    :model/QueryAction
    :model/DashboardTab
    :model/ModelIndex
    :model/ModelIndexValue
    ;; 48+
    :model/AuditLog
    :model/RecentViews
    :model/UserParameterValue
    ;; v49+
    :model/ApiKey
    ;; 51+
    :model/Notification
    :model/NotificationSubscription
    :model/NotificationHandler
    :model/NotificationRecipient
    :model/NotificationCard
    ;; 57+
    :model/Glossary
    ;; 58+
    :model/AuthIdentity
    :model/Document
    :model/DocumentBookmark
    :model/Comment
    :model/CommentReaction
    ;; 59+
    :model/Measure
    ;; 60+
    :model/OAuthClient
    :model/OAuthClientEvent
    :model/OAuthAuthorizationCode
    :model/OAuthAccessToken
    :model/OAuthRefreshToken
    :model/Metabot
    :model/MetabotConversation
    :model/MetabotMessage
    :model/MetabotFeedback
    :model/MetabotSourceFeedback
    :model/MetabotUsedTable
    :model/MetabotLlmCall
    :model/MetabotToolCall
    :model/MetabotPrompt
    :model/MetabotPromptSnapshot
    :model/OsiAiContext
    ;; 61+, by table name: migrations create and seed it on every edition, but its model is EE-only
    :metabot_permissions
    ;; 62+
    :model/Exploration
    :model/ExplorationThread
    :model/ExplorationBlock
    :model/ExplorationPage
    :model/ExplorationThreadTimeline
    :model/ExplorationQuery
    :model/ExplorationBookmark
    ;; 63+
    :model/McpFeedback
    :model/Transform
    :model/TransformTag
    :model/TransformTransformTag
    :model/TransformJob
    :model/TransformJobTransformTag
    :model/TransformJobRun
    :model/TransformRun
    :model/TransformRunCancelation
    :model/TransformDagRun
    :model/McpGroupPermission]
   (when config/ee-available?
     [:model/MetabotGroupLimit
      :model/MetabotInstanceLimit
      :model/Sandbox
      :model/Tenant
      :model/ConnectionImpersonation
      :model/CustomVizPlugin
      :model/ContentDiagnosticsFinding
      :model/TransformTest
      :model/CardTest
      :model/ActionTest
      :model/SegmentTest
      :model/MeasureTest
      :model/DataTestRun
      :model/TestFixture
      :model/TestSuite
      :model/TestSuiteMember
      :model/TestSuiteRun
      :model/Workspace
      :model/WorkspaceDatabase
      :model/TableRemapping])))

(defn- objects->columns+values
  "Given a sequence of objects/rows fetched from the H2 DB, return a the `columns` that should be used in the `INSERT`
  statement, and a sequence of rows (as sequences)."
  [target-db-type objs]
  ;; Need to wrap the column names in quotes because Postgres automatically lowercases unquoted identifiers. (This
  ;; should be ok now that #16344 is resolved -- we might be able to remove this code entirely now. Quoting identifiers
  ;; is still a good idea tho.)
  (let [source-keys (keys (first objs))
        quote-fn    (partial mdb/quote-for-application-db (mdb/quoting-style target-db-type))
        dest-keys   (for [k source-keys]
                      (quote-fn (name k)))]
    {:cols dest-keys
     :vals (for [row objs]
             (map row source-keys))}))

(def ^:private chunk-size 100)

(defn- insert-chunk!
  "Insert of `chunk` of rows into the target database table with `table-name`."
  [target-db-type target-db-conn-spec table-name chunkk]
  (log/debugf "Inserting chunk of %d rows" (count chunkk))
  (try
    (let [{:keys [cols vals]} (objects->columns+values target-db-type chunkk)]
      (jdbc/insert-multi! target-db-conn-spec table-name cols vals {:transaction? false}))
    (catch SQLException e
      (log/error (with-out-str (jdbc/print-sql-exception-chain e)))
      (throw e))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *copy-h2-database-details*
  "Whether [[copy-data!]] (and thus [[metabase.cmd.load-from-h2/load-from-h2!]]) should copy connection details for H2
  Databases from the source application database. Normally disabled for security reasons. This is only here so we can
  disable this check for tests."
  false)

(defn- metabot-permissions-select
  "The HoneySQL fragment reading the `metabot_permissions` rows of existing groups only, since a dump made by an OSS
  build before the table was copied still holds the rows its own migrations seeded, which can point at group ids the
  source never had."
  []
  {:where [:in :group_id {:select [:id] :from [(t2/table-name :model/PermissionsGroup)]}]})

(def ^:private table-specs
  "The copy specs of the [[entities]] named by table, which have no model on some edition."
  {:metabot_permissions       {:skip?  false
                               :select metabot-permissions-select}
   :remote_sync_worktree      {:skip? false}
   :remote_sync_worktree_user {:skip? false}})

(defn- entity-spec
  "The copy spec of an entry of [[entities]]."
  [entity]
  (if (= "model" (namespace entity))
    (app-db-copy/spec entity)
    (or (table-specs entity)
        (throw (ex-info (format "%s has no app-db copy spec" entity) {:entity entity})))))

(defn- sql-for-selecting-instances-from-source-db [model]
  (let [{select-fragment :select} (entity-spec model)]
    (first
     (sql/format
      (merge {:select [[:*]]
              :from   [[(t2/table-name model)]]}
             (when select-fragment
               (select-fragment)))
      {:quoted false}))))

(defn- model-results-xform [model]
  (if-let [transform (:transform (entity-spec model))]
    (let [opts {:copy-h2-database-details? *copy-h2-database-details*}]
      (keep #(transform % opts)))
    identity))

(defn- copy-data! [^javax.sql.DataSource source-data-source target-db-type target-db-conn-spec]
  (with-open [source-conn (.getConnection source-data-source)]
    (doseq [model entities
            :let  [table-name (t2/table-name model)
                   sql        (sql-for-selecting-instances-from-source-db model)
                   results    (jdbc/reducible-query {:connection source-conn} sql)]]
      (transduce
       (comp (model-results-xform model)
             (partition-all chunk-size))
       ;; cnt    = the total number we've inserted so far
       ;; chunkk = current chunk to insert
       (fn
         ([cnt]
          (when (pos? cnt)
            (log/info (str " " (u/format-color :green "copied %s instances." cnt)))))
         ([cnt chunkk]
          (when (seq chunkk)
            (when (zero? cnt)
              (log/info (u/format-color :blue "Copying instances of %s..." (name model))))
            (try
              (insert-chunk! target-db-type target-db-conn-spec table-name chunkk)
              (catch Throwable e
                (throw (ex-info (trs "Error copying instances of {0}" (name model))
                                {:model (name model)}
                                e)))))
          (+ cnt (count chunkk))))
       0
       results))))

(defn- assert-has-no-users
  "Make sure [target] application DB has no users set up before we start copying data. This is a safety check to make
   sure we're not accidentally copying data into an existing application DB."
  [data-source]
  ;; check that there are no Users yet
  (let [[{:keys [cnt]}] (jdbc/query {:datasource data-source}
                                    (sql/format {:select [[[:count :*] :cnt]]
                                                 :from   [(t2/table-name :model/User)]
                                                 :where  [:not= :id config/internal-mb-user-id]}
                                                {:quoted false}))]
    (assert (integer? cnt))
    (when (pos? cnt)
      (throw (ex-info (trs "Target DB is already populated!")
                      {})))))

(defn- do-with-connection-rollback-only [conn f]
  (jdbc/db-set-rollback-only! conn)
  (f)
  (jdbc/db-unset-rollback-only! conn))

(defmacro ^:private with-connection-rollback-only
  "Make database transaction connection `conn` rollback-only until `body` completes successfully; then and only then
  disable rollback-only. This basically makes the load data operation an all-or-nothing affair (if it fails at some
  point, the whole transaction will rollback)."
  {:style/indent 1}
  [conn & body]
  `(do-with-connection-rollback-only ~conn (fn [] ~@body)))

(defmulti ^:private disable-db-constraints!
  {:arglists '([db-type conn-spec])}
  (fn [db-type _]
    db-type))

(defmethod disable-db-constraints! :postgres
  [_ conn]
  ;; make all of our FK constraints deferrable, on the partitioned tables rather than their partitions, which inherit
  ;; theirs. This only works on Postgres 9.4+ (December 2014)! (There's no pressing
  ;; reason to turn these back on at the conclusion of this script. It makes things more complicated since it doesn't
  ;; work if done inside the same transaction.)
  (doseq [{constraint :constraint_name, table :table_name} (jdbc/query
                                                            conn
                                                            (sql/format {:select [:tc.constraint_name :tc.table_name]
                                                                         :from   [[:information_schema.table_constraints :tc]]
                                                                         :where  [:and
                                                                                  [:= :tc.constraint_type "FOREIGN KEY"]
                                                                                  [:= :tc.table_schema [:current_schema]]
                                                                                  [:not [:exists {:select [1]
                                                                                                  :from   [[:pg_class :c]]
                                                                                                  :where  [:and
                                                                                                           [:= :c.relname :tc.table_name]
                                                                                                           [:= :c.relnamespace [:cast :tc.table_schema :regnamespace]]
                                                                                                           :c.relispartition]}]]]}
                                                                        {:quoted false}))]
    (jdbc/execute! conn [(format "ALTER TABLE \"%s\" ALTER CONSTRAINT \"%s\" DEFERRABLE" table constraint)]))
  ;; now enable constraint deferring for the duration of the transaction
  (jdbc/execute! conn ["SET CONSTRAINTS ALL DEFERRED"]))

(defmethod disable-db-constraints! :mysql
  [_ conn]
  (jdbc/execute! conn ["SET FOREIGN_KEY_CHECKS=0"]))

(defmethod disable-db-constraints! :h2
  [_ conn]
  (jdbc/execute! conn "SET REFERENTIAL_INTEGRITY FALSE"))

(defmulti ^:private reenable-db-constraints!
  {:arglists '([db-type conn-spec])}
  (fn [db-type _]
    db-type))

(defmethod reenable-db-constraints! :default [_ _]) ; no-op

;; For MySQL we need to re-enable FK checks when we're done
(defmethod reenable-db-constraints! :mysql
  [_ conn]
  (jdbc/execute! conn ["SET FOREIGN_KEY_CHECKS=1"]))

(defmethod reenable-db-constraints! :h2
  [_ conn]
  (jdbc/execute! conn "SET REFERENTIAL_INTEGRITY TRUE"))

(defn- do-with-disabled-db-constraints [db-type conn f]
  (step (trs "Temporarily disabling DB constraints...")
    (disable-db-constraints! db-type conn))
  (try
    (f)
    (finally
      (step (trs "Re-enabling DB constraints...")
        (reenable-db-constraints! db-type conn)))))

(defmacro ^:private with-disabled-db-constraints
  "Disable foreign key constraints for the duration of `body`."
  {:style/indent 2}
  [db-type conn & body]
  `(do-with-disabled-db-constraints ~db-type ~conn (fn [] ~@body)))

(defn- clear-existing-rows!
  "Make sure the target database is empty -- rows created by migrations (such as the magic permissions groups and
  default perms entries) need to be deleted so we can copy everything over from the source DB without running into
  conflicts."
  [target-db-type ^javax.sql.DataSource target-data-source]
  (with-open [conn (.getConnection target-data-source)
              stmt (.createStatement conn)]
    (with-disabled-db-constraints target-db-type {:connection conn}
      (try
        (.setAutoCommit conn false)
        (let [save-point (.setSavepoint conn)]
          (try
            (letfn [(add-batch! [^String sql]
                      (.addBatch stmt sql))]
              ;; do these in reverse order so child rows get deleted before parents
              (doseq [table-name (map t2/table-name (reverse entities))]
                (add-batch! (format (if (= target-db-type :postgres)
                                      "TRUNCATE TABLE %s CASCADE;"
                                      "TRUNCATE TABLE %s;")
                                    (name table-name)))))
            (.executeBatch stmt)
            (.commit conn)
            (catch Throwable e
              (try
                (.rollback conn save-point)
                (catch Throwable e2
                  (throw (Exception. (ex-message e2) e))))
              (throw e))))
        (finally
          (.setAutoCommit conn true))))))

(defn- autoinc-id?
  "Whether the table of an entry of [[entities]] has an auto-incrementing `id`."
  [entity]
  (not (false? (:sequence (entity-spec entity)))))

(defn- postgres-id-sequence-name
  "The name of the Postgres sequence of the `id` of the table of an entry of [[entities]]."
  [entity]
  (let [{:keys [sequence]} (entity-spec entity)]
    (if (string? sequence)
      sequence
      (str (name (t2/table-name entity)) "_id_seq"))))

(defmulti ^:private update-sequence-values!
  {:arglists '([db-type data-source])}
  (fn [db-type _]
    db-type))

(defmethod update-sequence-values! :default [_ _]) ; no-op

;; Update the sequence nextvals.
(defmethod update-sequence-values! :postgres
  [_db-type data-source]
  (jdbc/with-db-transaction [target-db-conn {:datasource data-source}]
    (step (trs "Setting Postgres sequence ids to proper values...")
      (doseq [model entities
              :when (autoinc-id? model)
              :let  [sql-args (sql/format {:select [[[:setval
                                                      [:inline (postgres-id-sequence-name model)]
                                                      [:coalesce {:select [[[:max :id]]] :from [(t2/table-name model)]} 1]
                                                      true]
                                                     :val]]}
                                          {:quoted false})]]
        (try
          (jdbc/db-query-with-resultset target-db-conn sql-args :val)
          (catch Throwable e
            (throw (ex-info (format "Error updating sequence values for %s: %s" model (ex-message e))
                            {:model model}
                            e))))))))

(defmethod update-sequence-values! :h2
  [_db-type data-source]
  (jdbc/with-db-transaction [target-db-conn {:datasource data-source}]
    (step (trs "Setting H2 sequence ids to proper values...")
      (doseq [e     entities
              :when (autoinc-id? e)
              :let  [table-name (name (t2/table-name e))
                     sql        (format "ALTER TABLE %s ALTER COLUMN ID RESTART WITH COALESCE((SELECT MAX(ID) + 1 FROM %s), 1)"
                                        table-name table-name)]]
        (jdbc/execute! target-db-conn sql)))))

(defn- metabot-permissions-seed-queries
  "The statements of the seed of changeset v61.98kjjhf, one for each metabot permission type, which dumps made by an OSS
  build before this table was copied lack for the source's magic groups."
  []
  (for [perm-type ["permission/metabot"
                   "permission/metabot-sql-generation"
                   "permission/metabot-nlq"
                   "permission/metabot-other-tools"]]
    (sql/format
     {:insert-into [[:metabot_permissions [:group_id :perm_type :perm_value]]
                    {:select [:pg.id [perm-type] ["yes"]]
                     :from   [[(t2/table-name :model/PermissionsGroup) :pg]]
                     :where  [:and
                              [:in :pg.magic_group_type ["admin" "all-internal-users" "data-analyst" "all-external-users"]]
                              [:not-exists {:select [1]
                                            :from   [[:metabot_permissions :mp]]
                                            :where  [:and [:= :mp.group_id :pg.id] [:= :mp.perm_type perm-type]]}]]}]}
     {:quoted false})))

(mu/defn- copy-application-db!
  "Impl for [[copy!]]."
  [source-db-type     :- [:enum :h2 :postgres :mysql]
   source-data-source :- (ms/InstanceOfClass javax.sql.DataSource)
   target-db-type     :- [:enum :h2 :postgres :mysql]
   target-data-source :- (ms/InstanceOfClass javax.sql.DataSource)]
  ;; make sure all model namespaces are loaded
  (doseq [ns-symb (cond->> (vals models.resolution/model->namespace)
                    (not config/ee-available?)
                    (remove #(str/starts-with? (str %) "metabase-enterprise")))]
    ;; Copying the application database requires every registered model namespace.
    #_{:clj-kondo/ignore [:metabase/modules]}
    (classloader/require ns-symb))
  ;; make sure the source database is up-do-date. Skip the encryption check: the source may legitimately be unencrypted
  ;; while MB_ENCRYPTION_SECRET_KEY is set for the target (enabling encryption while migrating off H2); rows are copied
  ;; as-is and [[metabase.cmd.load-from-h2/load-from-h2!]] encrypts the target afterwards.
  (step (trs "Set up {0} source database and run migrations..." (name source-db-type))
    (mdb.setup/setup-db! source-db-type source-data-source {:manage-encryption-state? false}))
  ;; make sure the dest DB is up-to-date
  ;;
  ;; don't need or want to run data migrations in the target DB, since the data is already migrated appropriately.
  ;; Skip the encryption check too: whatever it would write is truncated below along with the other migration-created
  ;; rows, and the caller decides the target's encryption state from the copied sentinel afterwards.
  (step (trs "Set up {0} target database and run migrations..." (name target-db-type))
    (mdb.setup/setup-db! target-db-type target-data-source {:manage-encryption-state? false}))
  ;; make sure target DB is empty
  (step (trs "Testing if target {0} database is already populated..." (name target-db-type))
    (assert-has-no-users target-data-source))
  ;; clear any rows created by the Liquibase migrations.
  (step (trs "Clearing default entries created by Liquibase migrations...")
    (clear-existing-rows! target-db-type target-data-source))
  ;; create a transaction and load the data.
  (jdbc/with-db-transaction [target-conn-spec {:datasource target-data-source}]
    ;; transaction should be set as rollback-only until it completes. Only then should we disable rollback-only so the
    ;; transaction will commit (i.e., only commit if the whole thing succeeds)
    (with-connection-rollback-only target-conn-spec
      ;; disable FK constraints for the duration of loading data.
      (with-disabled-db-constraints target-db-type target-conn-spec
        (copy-data! source-data-source target-db-type target-conn-spec))))
  ;; finally, update sequence values (if needed)
  (update-sequence-values! target-db-type target-data-source)
  (step (trs "Seeding metabot permissions for magic groups without any...")
    (doseq [statement (metabot-permissions-seed-queries)]
      (jdbc/execute! {:datasource target-data-source} statement))))

(mu/defn copy!
  "Copy data from a source application database into an empty destination application database, the rows of every
  remote sync worktree included."
  [source-db-type     :- [:enum :h2 :postgres :mysql]
   source-data-source :- (ms/InstanceOfClass javax.sql.DataSource)
   target-db-type     :- [:enum :h2 :postgres :mysql]
   target-data-source :- (ms/InstanceOfClass javax.sql.DataSource)]
  (mdb/with-all-worktrees-scope
    (copy-application-db! source-db-type source-data-source target-db-type target-data-source)))
