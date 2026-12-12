(ns metabase.app-db.worktree-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-worktrees-test :as schema-worktrees-test]
   [metabase.app-db.worktree :as mdb.worktree]
   [metabase.config.core :as config]
   [metabase.global-system.mutable-component :as mc]
   [metabase.models.resolution :as models.resolution]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.models.table-workspace-copy :as table-workspace-copy]
   [metabase.warehouse-schema.workspace-copy-test-util :refer [with-copy-worktrees]]
   [toucan2.core :as t2]
   [toucan2.tools.compile :as t2.compile]))

(set! *warn-on-reflection* true)

(use-fixtures :once (fixtures/initialize :db))

(def ^:private synced-table-allowlist
  "The models of synced content tables without `worktree_id` or the hook; a synced table without the scope is a bug unless remote
  sync never syncs it per worktree, so this is expected to stay empty."
  #{})

(def ^:private referencing-table-allowlist
  "The models of tables reaching synced content through foreign keys without `worktree_id` and the hook; scope such a table unless a
  decision keeps it instance-wide."
  #{;; They are of the main app only, shared across worktrees like data permissions.
    :model/Metabot
    :model/MetabotPrompt
    :model/Permissions
    :model/Sandbox
    :model/Tenant})

(def ^:private scoped-tables
  "The models of other tables, with `worktree_id` and the hook; scope a table whose rows belong to one worktree's
  content: logs of content activity, polymorphic references to content such as revisions, view logs, recent views and
  comments, and per-worktree caches."
  #{;; They point at content polymorphically, by model and id or entity id, without a foreign key.
    :model/AuditLog
    :model/BookmarkOrdering
    :model/CacheConfig
    :model/ChangeLog
    :model/Comment
    :model/CommentReaction
    :model/ModerationReview
    :model/RecentViews
    :model/Revision
    :model/ViewLog
    ;; They are dependency and analysis records keyed by entity ids.
    :model/AnalysisFinding
    :model/AnalysisFindingError
    :model/AnalysisFindingStatus
    :model/Dependency
    :model/DependencyStatus
    :model/RemoteSyncObject
    :model/ResultMetadataStatus
    ;; They are usage metadata and source replacement records keyed by entity ids.
    :model/ReplacementRun
    :model/StoredResult
    :model/SourceDimensionDaily
    :model/SourceDimensionProfileDaily
    :model/SourceMetricDaily
    :model/SourceSegmentCompositeDaily
    :model/SourceSegmentDaily
    ;; They are notifications whose payload names content polymorphically.
    :model/Notification
    :model/NotificationHandler
    :model/NotificationRecipient
    :model/NotificationSubscription
    ;; They are runs and logs of each worktree.
    :model/DataTestRun
    :model/QueryExecution
    :model/RemoteSyncTask
    :model/TaskHistory
    :model/TaskRun
    ;; The copies of tables that the transforms of a worktree wrote into a workspace.
    :model/FieldWorkspaceCopy
    :model/TableWorkspaceCopy})

(def ^:private unscoped-tables
  "The models of other tables, without `worktree_id` or the hook; leave instance-wide data unscoped."
  #{;; Instance-wide data: warehouse metadata, users, groups, sessions, settings, Metabot, tenants, transform jobs and
    ;; the like.
    :model/AgentApiCallLog
    :model/AiUsageLog
    :model/ApiKey
    :model/ApiKeyUsageLog
    :model/ApplicationPermissionsRevision
    :model/AuthIdentity
    :model/Channel
    :model/ChannelTemplate
    :model/CloudMigration
    :model/CollectionPermissionGraphRevision
    :model/ConnectionImpersonation
    :model/ContentTranslation
    :model/Session
    :model/User
    :model/DataComplexityScore
    :model/Undo
    :model/DataPermissions
    :model/DatabaseRouter
    :model/EmbeddingSdkReact18Host
    :model/EmbeddingTheme
    :model/ImpersonationQueryCache
    :model/LoginHistory
    :model/McpFeedback
    :model/McpGroupPermission
    :model/McpQueryHandle
    :model/McpSessionLog
    :model/McpToolCallLog
    :model/Database
    :model/Field
    :model/FieldValues
    :model/Table
    :model/MetadataSyncHashCache
    :model/MetadataSyncMergedHash
    :model/MetabotConversation
    :model/MetabotFeedback
    :model/MetabotGroupLimit
    :model/MetabotInstanceLimit
    :model/MetabotLlmCall
    :model/MetabotMessage
    :model/MetabotPermissions
    :model/MetabotPromptSnapshot
    :model/MetabotSourceFeedback
    :model/MetabotToolCall
    :model/MetabotUsedTable
    :model/OAuthAccessToken
    :model/OAuthAuthorizationCode
    :model/OAuthClient
    :model/OAuthClientEvent
    :model/OAuthRefreshToken
    :model/OsiAiContext
    :model/PermissionPreviewSession
    :model/PermissionsGroup
    :model/PermissionsGroupMembership
    :model/PermissionsRevision
    :model/PremiumFeaturesCache
    :model/Query
    :model/QueryCache
    :model/RemoteSyncWorktree
    :model/SearchIndexMetadata
    :model/Secret
    :model/SecurityAdvisory
    :model/SemanticSearchTokenTracking
    :model/Setting
    :model/SqlParsingShadowDifference
    :model/SsoRelayState
    :model/SupportAccessGrantLog
    :model/TableRemapping
    :model/TransformJob
    :model/TransformJobRun
    :model/UserKeyValue
    :model/Workspace
    :model/WorkspaceDatabase})

(def ^:private worktree-reference-tables
  "The models of other tables, with `worktree_id` but without the hook, since the column names a worktree rather than
  scoping the row."
  #{;; Its worktree_id is the user's checked-out worktree.
    :model/RemoteSyncWorktreeUser})

(defn- model-table
  "The lower-cased table of `model`."
  [model]
  (u/lower-case-en (name (t2/table-name model))))

(defn- tables-of
  "The lower-cased tables of the loaded ones of `models`."
  [models]
  (into #{} (comp (filter #(isa? % :metabase/model)) (map model-table)) models))

(defn- model-tables
  "The lower-cased tables of every loaded model."
  []
  (tables-of (keys models.resolution/model->namespace)))

(defn- content-roots
  "The lower-cased tables of every model that remote sync syncs, of the models loaded."
  []
  (tables-of (remove #{:default} (remote-sync/synced-models))))

(defn- paths-to-content
  "Each table of `schema` that reaches one of `roots` through foreign keys, other than those on `worktree_id`,
  self-references and those to one of the unscoped tables `stops`, mapped to the path of `table.column -> parent`
  steps it takes."
  [schema roots stops]
  (loop [paths (into {} (map (fn [root] [root [root]])) roots)]
    (let [found (into {}
                      (for [[table {:keys [fks]}] schema
                            :when                 (not (contains? paths table))
                            [column parent]       fks
                            :when                 (and (contains? paths parent)
                                                       (not (contains? stops parent))
                                                       (not= "worktree_id" column)
                                                       (not= table parent))]
                        [table (into [(str table "." column " -> " parent)] (paths parent))]))]
      (if (empty? found)
        paths
        (recur (merge found paths))))))

(defn- hooked-tables
  "The lower-cased tables of the loaded models that derive `:hook/worktree-id`."
  []
  (into #{}
        (comp (filter #(= "model" (namespace %)))
              (map model-table))
        (descendants :hook/worktree-id)))

(defn- decision
  "The decision the app DB and the models make for `table`: `:scoped`, `:unscoped` or `:worktree-reference`, or the
  pair of facts that match none of them."
  [schema hooked table]
  (let [column? (contains? (schema-worktrees-test/worktree-tables schema) table)
        hook?   (contains? hooked table)]
    (cond
      (and column? hook?)               :scoped
      (and (not column?) (not hook?))   :unscoped
      (and column? (not hook?))         :worktree-reference
      :else                             :hook-without-column)))

(defn- mismatches
  "The lines naming each of `tables` whose decision differs from `expected`, a fn of the table, with `paths` when given."
  [schema hooked tables expected paths]
  (for [table (sort tables)
        :let  [actual (decision schema hooked table)]
        :when (not= (expected table) actual)]
    (cond-> (format "%s: expected %s, found %s" table (expected table) actual)
      (paths table) (str " (" (str/join ", " (paths table)) ")"))))

(deftest synced-content-tables-are-scoped-test
  (when config/ee-available?
    (models.resolution/load-all-models!)
    (testing "every synced content table has worktree_id and its models derive :hook/worktree-id"
      (let [schema (schema-worktrees-test/app-db-schema)
            roots  (set/difference (set/intersection (content-roots) (set (keys schema)))
                                   (tables-of synced-table-allowlist))
            bad    (mismatches schema (hooked-tables) roots (constantly :scoped) {})]
        (is (empty? bad) (str "Synced content tables that are not scoped:\n" (str/join "\n" bad)))))))

(deftest tables-referencing-synced-content-are-scoped-test
  (when config/ee-available?
    (models.resolution/load-all-models!)
    (testing "every table reaching synced content through foreign keys has worktree_id and the hook"
      (let [schema (schema-worktrees-test/app-db-schema)
            roots  (content-roots)
            paths  (select-keys (paths-to-content schema roots (tables-of referencing-table-allowlist)) (keys schema))
            tables (set/difference (set/intersection (set (keys paths)) (model-tables))
                                   roots
                                   (tables-of referencing-table-allowlist))
            bad    (mismatches schema (hooked-tables) tables (constantly :scoped) paths)]
        (is (empty? bad) (str "Tables reaching synced content that are not scoped:\n" (str/join "\n" bad)))))))

(deftest remaining-tables-match-decisions-test
  (when config/ee-available?
    (models.resolution/load-all-models!)
    (testing "every remaining app DB table with a model is in exactly one decision set and matches it"
      (let [schema    (schema-worktrees-test/app-db-schema)
            hooked    (hooked-tables)
            roots     (content-roots)
            reaching  (set (keys (paths-to-content schema roots (tables-of referencing-table-allowlist))))
            remaining (set/difference (set/intersection (set (keys schema)) (model-tables)) roots reaching)
            decisions (update-vals {:scoped             scoped-tables
                                    :unscoped           unscoped-tables
                                    :worktree-reference worktree-reference-tables}
                                   tables-of)
            listed    (reduce into #{} (vals decisions))
            expected  (into {} (for [[d tables] decisions, table tables] [table d]))]
        (is (= (count listed) (reduce + (map count (vals decisions))))
            (str "Tables in more than one decision set:\n"
                 (str/join "\n" (sort (for [[table n] (frequencies (mapcat seq (vals decisions))) :when (> n 1)] table)))))
        (is (empty? (set/difference remaining listed))
            (str "Tables whose models are in no decision set:\n"
                 (str/join "\n" (for [table (sort (set/difference remaining listed))]
                                  (format "%s %s" (pr-str table) (decision schema hooked table))))))
        (is (empty? (set/difference listed remaining))
            (str "Stale entries of the decision sets:\n" (str/join "\n" (sort (set/difference listed remaining)))))
        (let [bad (mismatches schema hooked (set/intersection remaining listed) expected {})]
          (is (empty? bad) (str "Tables that do not match their decision:\n" (str/join "\n" bad))))))))

(defn- visible-ids
  "The ids among `ids` of the rows of `model` that a thread working in `scope` reads."
  [scope model ids]
  (mdb/do-with-worktree-scope scope (fn []
                                      (set (t2/select-pks-set model :id [:in ids])))))

(deftest content-is-isolated-per-worktree-test
  (when config/ee-available?
    (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}       {:branch "test-branch"}
                   :model/RemoteSyncWorktree {other-worktree-id :id} {:branch "other-branch"}
                   :model/Collection         {main-collection-id :id} {}
                   :model/Card               {main-card-id :id}       {:collection_id main-collection-id}
                   :model/Dashboard          {main-dashboard-id :id}  {:collection_id main-collection-id}]
      (let [worktree-scope       {:type :worktree :worktree-id worktree-id}
            other-worktree-scope {:type :worktree :worktree-id other-worktree-id}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Collection {collection-id :id} {}
                         :model/Card       {card-id :id}       {:collection_id collection-id}
                         :model/Dashboard  {dashboard-id :id}  {:collection_id collection-id}]
            (doseq [[model main-id worktree-row-id] [[:model/Collection main-collection-id collection-id]
                                                     [:model/Card main-card-id card-id]
                                                     [:model/Dashboard main-dashboard-id dashboard-id]]
                    :let [ids [main-id worktree-row-id]]]
              (testing model
                (testing "worktree reads its own rows and not default worktree's"
                  (is (= #{worktree-row-id} (visible-ids worktree-scope model ids))))
                (testing "default worktree reads its own rows and not worktree's"
                  (is (= #{main-id} (visible-ids mdb/default-worktree-scope model ids))))
                (testing "other worktree reads neither"
                  (is (= #{} (visible-ids other-worktree-scope model ids))))
                (testing "scope of every worktree reads both"
                  (is (= (set ids) (visible-ids {:type :all} model ids))))))))))))

(deftest same-entity-id-in-main-app-and-worktree-test
  (when config/ee-available?
    (let [entity-id "worktreetestentityid1"]
      (mt/with-temp [:model/RemoteSyncWorktree {worktree-id :id}  {:branch "test-branch"}
                     :model/Card               {main-card-id :id} {:entity_id entity-id}]
        (mdb/with-worktree-scope worktree-id
          (mt/with-temp [:model/Card {card-id :id} {:entity_id entity-id}]
            (testing "worktree copy is its own row"
              (is (not= main-card-id card-id)))
            (testing "entity id names worktree copy in worktree"
              (is (= card-id (t2/select-one-pk :model/Card :entity_id entity-id))))
            (testing "entity id names default worktree row in default worktree"
              (is (= main-card-id (mdb/with-default-worktree-scope
                                    (t2/select-one-pk :model/Card :entity_id entity-id)))))))))))

(defn- compiled-select
  "The SQL of a select of `model` in `scope`, on H2."
  [scope model]
  (mdb/do-with-worktree-scope scope #(first (t2.compile/compile (t2/select model :id 5 :active true)))))

(deftest views-without-copy-records-test
  (testing "on an instance with no copy record, a worktree reads the views it always read, and the default worktree the
            stored rows; a change of these strings can change which indexes a query uses"
    (when (= :h2 (mdb/db-type))
      (with-copy-worktrees []
        (let [worktree {:type :worktree :worktree-id 7}]
          (is (= (str "SELECT * FROM \"V_WORKTREE_TABLE\" AS \"METABASE_TABLE\" "
                      "WHERE ((\"ACTIVE\" = true) AND (\"ID\" = 5)) AND (\"METABASE_TABLE\".\"WORKTREE_ID\" = 7)")
                 (compiled-select worktree :model/Table)))
          (is (= (str "SELECT * FROM \"V_WORKTREE_FIELD\" AS \"METABASE_FIELD\" "
                      "WHERE ((\"ACTIVE\" = true) AND (\"ID\" = 5)) AND (\"METABASE_FIELD\".\"WORKTREE_ID\" = 7)")
                 (compiled-select worktree :model/Field)))
          (is (= "SELECT * FROM \"METABASE_TABLE\" WHERE (\"ACTIVE\" = true) AND (\"ID\" = 5)"
                 (compiled-select mdb/default-worktree-scope :model/Table)))
          (is (= "SELECT * FROM \"METABASE_FIELD\" WHERE (\"ACTIVE\" = true) AND (\"ID\" = 5)"
                 (compiled-select mdb/default-worktree-scope :model/Field))))))))

(deftest with-stored-rows-test
  (testing "with-stored-rows reads the stored rows in the worktree of the thread"
    (is (= {:type :worktree :worktree-id 7 :stored-rows? true}
           (mdb/with-worktree-scope 7 (mdb/with-stored-rows (mdb/worktree-scope)))))
    (is (= (assoc mdb/default-worktree-scope :stored-rows? true)
           (mdb/with-default-worktree-scope (mdb/with-stored-rows (mdb/worktree-scope))))))
  (testing "in every worktree at once, the scope stays as it is"
    (is (= mdb/all-worktrees-scope
           (mdb/with-all-worktrees-scope (mdb/with-stored-rows (mdb/worktree-scope))))))
  (testing "while the default worktree has copy records, another worktree reads Tables and Fields"
    (with-copy-worktrees [mdb/default-worktree-id]
      (let [views (fn [scope model]
                    (let [sql (u/lower-case-en (compiled-select scope model))]
                      (cond
                        (str/includes? sql "v_worktree_workspace_") :copy-views
                        (str/includes? sql "v_worktree_")           :worktree-views)))]
        (doseq [model [:model/Table :model/Field]]
          (testing (str model ", through the copy views")
            (is (= :copy-views (views {:type :worktree :worktree-id 7} model))))
          (testing (str model ", with stored-rows?, through the views without the copy records")
            (is (= :worktree-views (views {:type :worktree :worktree-id 7 :stored-rows? true} model)))))))))

(defn- age-copy-worktrees!
  "Make what this thread knows about copy records `seconds` older, as if it had been read that long ago."
  [seconds]
  (let [ns-ago (* (long seconds) 1000 1000 1000)]
    (mc/swap! @#'mdb.worktree/copy-worktrees (fn [state]
                                               (-> state
                                                   (update :read-at - ns-ago)
                                                   (update :seen-at update-vals #(- % ns-ago)))))))

(deftest committed-copy-is-read-after-a-long-copy-transaction-test
  (testing "a copy record written in a transaction that stays open for over 60 s is read as soon as it is committed"
    ;; committed rows, outside a transaction, so that the threads below see them
    (mt/with-model-cleanup [:model/Database]
      (let [db-id    (t2/insert-returning-pk! :model/Database {:name "long copy transaction" :engine :h2 :details {}})
            table-id (t2/insert-returning-pk! :model/Table {:db_id db-id :name "T" :active false})
            read-it  #(deref (future {:copies? (mdb/default-worktree-copies?)
                                      :active  (t2/select-one-fn :active :model/Table :id table-id)}))]
        (with-copy-worktrees []
          (let [written      (promise)
                commit       (promise)
                after-commit (promise)
                writer       (future
                               (t2/with-transaction [_]
                                 ;; registered before the copy write, so it runs before the write's own callbacks
                                 (mdb/do-after-commit #(deliver after-commit (read-it)))
                                 (table-workspace-copy/replace-table-copies! [{:table_id table-id, :fields []}])
                                 (deliver written true)
                                 @commit))]
            @written
            (age-copy-worktrees! 61)
            (testing "premise: while the write is not committed, another thread reads the Table as inactive"
              (is (false? (:active (read-it)))))
            (deliver commit true)
            @writer
            (testing "premise: the record is committed"
              (is (= 1 (t2/count :model/TableWorkspaceCopy :table_id table-id))))
            (testing "right after the commit"
              (is (= {:copies? true, :active true} @after-commit)))
            (testing "once the write is done"
              (is (= {:copies? true, :active true} (read-it))))))))))

(deftest rolled-back-copy-write-is-forgotten-test
  (testing "a copy write that rolls back leaves no worktree that this process reads with copy records"
    (with-copy-worktrees []
      (t2/with-transaction [_conn nil {:rollback-only true}]
        (mdb/add-copy-worktree! mdb/default-worktree-id)
        (testing "premise: inside the write's transaction, the default worktree reads its copy records"
          (is (true? (mdb/default-worktree-copies?)))))
      (is (false? (mdb/default-worktree-copies?))))))

(deftest one-thread-refreshes-an-expired-answer-test
  (testing "when the answer about copy records is too old, threads that need it at once read the app DB once"
    (let [reads   (atom 0)
          read-at (- (System/nanoTime) (* 61 1000 1000 1000))]
      (mc/with-bindings {@#'mdb.worktree/copy-worktrees {:read-ids (fn []
                                                                     (swap! reads inc)
                                                                     (Thread/sleep 200)
                                                                     #{})
                                                         :read-at  read-at
                                                         :seen-at  {}}}
        (let [start   (promise)
              threads (doall (repeatedly 10 #(future @start (mdb/default-worktree-copies?))))]
          (deliver start true)
          (testing "each thread answers from the state it has"
            (is (= (repeat 10 false) (map deref threads))))
          (is (= 1 @reads)))))))

(deftest shared-rows-read-the-same-through-the-views-test
  (testing "a Table and a Field with no copy record read through the workspace views as their stored rows, flags
            included"
    (doseq [flag (when config/ee-available? [true false])]
      (testing (str "flags " flag)
        (mt/with-temp [:model/Table {table-id :id} {:active                  flag
                                                    :show_in_getting_started flag
                                                    :is_upload               flag
                                                    :is_writable             flag
                                                    :database_require_filter flag}
                       :model/Field {field-id :id} {:table_id                   table-id
                                                    :active                     flag
                                                    :json_unfolding             flag
                                                    :preview_display            flag
                                                    :database_indexed           flag
                                                    :database_is_auto_increment flag
                                                    :database_is_generated      flag
                                                    :database_is_nullable       flag
                                                    :database_is_pk             flag
                                                    :database_partitioned       flag
                                                    :database_required          flag}]
          (worktree.tu/with-worktree [worktree-id]
            (doseq [[model id] {:model/Table table-id, :model/Field field-id}
                    :let [stored (into {} (mdb/with-stored-rows-scope (t2/select-one model :id id)))]]
              (testing (str model)
                (testing "premise: the row has the flag"
                  (is (= flag (:active stored))))
                (with-copy-worktrees [mdb/default-worktree-id]
                  (when (= :h2 (mdb/db-type))
                    (testing "premise: the default worktree reads the view"
                      (is (str/includes? (compiled-select mdb/default-worktree-scope model) "V_WORKSPACE_"))))
                  (testing "in the default worktree"
                    (is (= stored (into {} (t2/select-one model :id id)))))
                  (testing "in another worktree"
                    (is (= stored (select-keys (mdb/with-worktree-scope worktree-id (t2/select-one model :id id))
                                               (keys stored))))))))))))))
