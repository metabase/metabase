(ns metabase.app-db.worktree-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.app-db.core :as mdb]
   [metabase.app-db.schema-worktrees-test :as schema-worktrees-test]
   [metabase.config.core :as config]
   [metabase.models.resolution :as models.resolution]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.worktree-test-util :as worktree.tu]
   [metabase.test :as mt]
   [metabase.test.fixtures :as fixtures]
   [metabase.util :as u]
   [metabase.warehouse-schema.workspace-copy-test-util
    :as workspace-copy.tu
    :refer [with-copies-known with-copies-read]]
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
    ;; They are the copies of tables in the workspace of each worktree.
    :model/TableRemapping})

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
    :model/TransformJob
    :model/TransformJobRun
    :model/UserKeyValue
    :model/WorkspaceDatabase})

(def ^:private worktree-reference-tables
  "The models of other tables, with `worktree_id` but without the hook, since the column names a worktree rather than
  scoping the row."
  #{;; Its worktree_id is the user's checked-out worktree.
    :model/RemoteSyncWorktreeUser
    ;; Its worktree_id is the worktree whose workspace it is, if any.
    :model/Workspace})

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

(deftest reads-without-copies-test
  (testing "in a worktree with no copies, a reader gets the stored rows that are no part of a copy: a worktree through
            the views that overlay them with its user settings, the default worktree the tables; a change of these
            strings can change which indexes a query uses"
    (when (= :h2 (mdb/db-type))
      (with-copies-known false
        (let [worktree {:type :worktree :worktree-id 7}]
          (is (= (str "SELECT * FROM \"V_WORKTREE_TABLE\" AS \"METABASE_TABLE\" "
                      "WHERE ((\"ACTIVE\" = true) AND (\"ID\" = 5)) AND (\"METABASE_TABLE\".\"WORKTREE_ID\" = 7)")
                 (compiled-select worktree :model/Table)))
          (is (= (str "SELECT * FROM \"V_WORKTREE_FIELD\" AS \"METABASE_FIELD\" "
                      "WHERE ((\"ACTIVE\" = true) AND (\"ID\" = 5)) AND (\"METABASE_FIELD\".\"WORKTREE_ID\" = 7)")
                 (compiled-select worktree :model/Field)))
          (is (= (str "SELECT * FROM \"METABASE_TABLE\" WHERE ((\"ACTIVE\" = true) AND (\"ID\" = 5)) "
                      "AND (\"METABASE_TABLE\".\"REMAPPING_WORKTREE_ID\" IS NULL)")
                 (compiled-select mdb/default-worktree-scope :model/Table)))
          (is (= (str "SELECT * FROM \"METABASE_FIELD\" WHERE ((\"ACTIVE\" = true) AND (\"ID\" = 5)) "
                      "AND (\"METABASE_FIELD\".\"REMAPPING_WORKTREE_ID\" IS NULL)")
                 (compiled-select mdb/default-worktree-scope :model/Field))))))))

(defn- count-reads!
  "Call `thunk` with every worktree having copies, and return the worktree ids for which a scope read whether its
  worktree has copies, in order."
  [thunk]
  (let [reads (atom [])]
    (workspace-copy.tu/do-with-copies-read! (fn [worktree-id] (swap! reads conj worktree-id) true) thunk)
    @reads))

(deftest copies-fact-of-a-scope-test
  (let [read-table #(t2/select-one :model/Table :id 0)
        read-field #(t2/select-one :model/Field :id 0)]
    (testing "a scope reads whether its worktree has copies at its first read of a Table or a Field, once"
      (is (= [7] (count-reads! #(mdb/with-worktree-scope 7 (read-table) (read-field) (read-table))))))
    (testing "a scope that reads no Table or Field reads nothing"
      (is (= [] (count-reads! #(mdb/with-worktree-scope 7 (t2/select-one :model/User :id 0))))))
    (testing "a scope of the same worktree inside it reads nothing again, in each of its forms"
      (is (= [7] (count-reads! #(mdb/with-worktree-scope 7
                                  (read-table)
                                  (mdb/with-worktree-scope 7 (read-field))
                                  (mdb/with-copy-rows-scope 7 (mdb/with-stored-rows (read-field)))
                                  (mdb/with-stored-rows (read-field)))))))
    (testing "a scope of another worktree inside it reads its own, which ends with it"
      (is (= [7 1 1] (count-reads! #(mdb/with-worktree-scope 7
                                      (read-table)
                                      (mdb/with-default-worktree-scope (read-table))
                                      (mdb/with-worktree-scope 7 (read-table))
                                      (mdb/with-default-worktree-scope (read-table))
                                      (mdb/with-worktree-scope 7 (read-table)))))))
    (testing "the stored rows and the rows of copies need no read"
      (is (= [] (count-reads! #(do (mdb/with-stored-rows-scope (read-table))
                                   (mdb/with-copy-rows-scope 7 (read-field)))))))
    (testing "the scope of every worktree reads nothing, and has no copies"
      (is (= [] (count-reads! #(mdb/with-all-worktrees-scope (read-table) (is (false? (mdb/worktree-copies?))))))))
    (testing "a thread that bound no scope reads at each use"
      (is (= [1 1] (count-reads! #(do (read-table) (read-field))))))
    (testing "a future shares the scope that it inherits"
      (is (= [7] (count-reads! #(mdb/with-worktree-scope 7 (read-table) @(future (read-field)))))))
    (testing "a scope stored as a value and bound again reads again"
      (is (= [7 7] (count-reads! #(let [scope (mdb/with-worktree-scope 7 (read-table) (mdb/worktree-scope))]
                                    (is (nil? (meta scope)))
                                    (mdb/do-with-worktree-scope scope read-table))))))))

(deftest copies-fact-follows-the-writes-of-its-scope-test
  (let [read-copies (fn [answers]
                      (let [answers (atom answers)]
                        (fn [_worktree-id] (ffirst (swap-vals! answers rest)))))]
    (testing "a write of copies makes the scope read that it has them, with no read"
      (workspace-copy.tu/do-with-copies-read!
       (read-copies [false])
       #(mdb/with-worktree-scope 7
          (is (false? (mdb/worktree-copies?)))
          (mdb/copies-written!)
          (is (true? (mdb/worktree-copies?))))))
    (testing "a delete of copies makes the scope read again"
      (workspace-copy.tu/do-with-copies-read!
       (read-copies [true false])
       #(mdb/with-worktree-scope 7
          (is (true? (mdb/worktree-copies?)))
          (mdb/copies-deleted!)
          (is (false? (mdb/worktree-copies?))))))
    (testing "a write in a transaction that rolls back makes the scope read again"
      (workspace-copy.tu/do-with-copies-read!
       (read-copies [false false])
       #(mdb/with-worktree-scope 7
          (is (false? (mdb/worktree-copies?)))
          (t2/with-transaction [_conn nil {:rollback-only true}]
            (mdb/copies-written!)
            (is (true? (mdb/worktree-copies?))))
          (is (false? (mdb/worktree-copies?))))))
    (testing "a write in a scope of the same worktree inside it is read by the outer scope"
      (workspace-copy.tu/do-with-copies-read!
       (read-copies [false])
       #(mdb/with-worktree-scope 7
          (is (false? (mdb/worktree-copies?)))
          (mdb/with-copy-rows-scope 7 (mdb/copies-written!))
          (is (true? (mdb/worktree-copies?))))))))

(deftest scope-fact-test
  (let [reads (atom [])
        fact  (fn [k] (mdb/scope-fact k #(do (swap! reads conj k) (count @reads))))
        reads! (fn [thunk] (reset! reads []) (thunk) @reads)]
    (testing "a scope reads a fact once, also in a scope of the same worktree inside it, and keeps a nil"
      (is (= [[:a 1] :b] (reads! #(mdb/with-worktree-scope 7
                                    (is (= 1 (fact [:a 1])))
                                    (is (= 1 (fact [:a 1])))
                                    (mdb/with-copy-rows-scope 7 (is (= 1 (fact [:a 1]))))
                                    (is (nil? (mdb/scope-fact :b (fn [] (swap! reads conj :b) nil))))
                                    (is (nil? (mdb/scope-fact :b (fn [] (swap! reads conj :b) 0)))))))))
    (testing "a scope of another worktree inside it reads its own"
      (is (= [[:a 1] [:a 1] [:a 1]] (reads! #(mdb/with-worktree-scope 7
                                               (fact [:a 1])
                                               (mdb/with-worktree-scope 8 (fact [:a 1]))
                                               (mdb/with-stored-rows-scope (fact [:a 1]))
                                               (fact [:a 1]))))))
    (testing "a change makes the scope read again"
      (is (= [[:a 1] [:a 1]] (reads! #(mdb/with-worktree-scope 7
                                        (fact [:a 1])
                                        (mdb/scope-facts-changed!)
                                        (fact [:a 1]))))))
    (testing "the scope of every worktree, and a thread that bound no scope, read at each use"
      (is (= [[:a 1] [:a 1] [:a 1] [:a 1]] (reads! #(do (mdb/with-all-worktrees-scope (fact [:a 1]) (fact [:a 1]))
                                                        (fact [:a 1])
                                                        (fact [:a 1]))))))))

(deftest with-stored-rows-test
  (testing "with-stored-rows reads the stored rows in the worktree of the thread"
    (is (= {:type :worktree :worktree-id 7 :stored-rows? true}
           (mdb/with-worktree-scope 7 (mdb/with-stored-rows (mdb/worktree-scope)))))
    (is (= (assoc mdb/default-worktree-scope :stored-rows? true)
           (mdb/with-default-worktree-scope (mdb/with-stored-rows (mdb/worktree-scope))))))
  (testing "in every worktree at once, the scope stays as it is"
    (is (= mdb/all-worktrees-scope
           (mdb/with-all-worktrees-scope (mdb/with-stored-rows (mdb/worktree-scope))))))
  (testing "inside the scope of the copies of a worktree, the scope stays as it is"
    (is (= {:type :worktree :worktree-id 7 :copy-rows? true}
           (mdb/with-copy-rows-scope 7 (mdb/with-stored-rows (mdb/worktree-scope))))))
  (testing "while it has copies, another worktree reads Tables and Fields"
    (with-copies-known true
      (let [reads (fn [scope model]
                    (let [sql (u/lower-case-en (compiled-select scope model))]
                      (cond
                        ;; H2 and PostgreSQL quote a name with ", MySQL with `
                        (re-find #" from [\"`]v_worktree_(table|field)_copies[\"`] as .*[\"`]worktree_id[\"`] = 7" sql)
                        :copies

                        (re-find #" from [\"`]v_worktree_(table|field)[\"`] as .*[\"`]worktree_id[\"`] = 7" sql)
                        :overlay

                        (re-find #" from [\"`]metabase_(table|field)[\"`] where .*[\"`]remapping_worktree_id[\"`] = 7" sql)
                        :rows-of-copies)))]
        (doseq [model [:model/Table :model/Field]]
          (testing (str model ", through the views that show the copies")
            (is (= :copies (reads {:type :worktree :worktree-id 7} model))))
          (testing (str model ", with stored-rows?, through the views without the rows of copies, with no copy in the "
                        "place of a Table")
            (is (= :overlay (reads {:type :worktree :worktree-id 7 :stored-rows? true} model))))
          (testing (str model ", with copy-rows?, the rows of its copies as they are stored")
            (is (= :rows-of-copies (reads {:type :worktree :worktree-id 7 :copy-rows? true} model)))))))))

(deftest copy-rows-scope-test
  (testing "the stored rows of a copy repeat the names of its target, and each form of the stored-rows scope reads one of them"
    (mt/with-temp [:model/Database {db-id :id} {}
                   :model/Table    {target :id} {:db_id db-id :schema "S" :name "T"}
                   :model/Field    {target-field :id} {:table_id target :name "F"}]
      (with-copies-read
        (worktree.tu/with-worktree [w]
          (let [raw       (fn [model & conditions]
                            (mdb/with-all-worktrees-scope
                              (apply t2/select-fn->fn :id :remapping_worktree_id (t2/table-name model) conditions)))
                tables    #(t2/select-pks-set :model/Table :db_id db-id :schema "S" :name "T")
                fields    #(t2/select-pks-set :model/Field :name "F" :table_id [:in (keys (raw :model/Table :db_id db-id))])
                insert!   (fn [worktree-id]
                            (mdb/with-copy-rows-scope worktree-id
                              ;; as whoever writes a copy does
                              (mdb/copies-written!)
                              (let [copy (t2/insert-returning-pk! :model/Table {:db_id db-id :schema "S" :name "T" :active true})]
                                [copy (t2/insert-returning-pk! :model/Field {:table_id      copy
                                                                             :name          "F"
                                                                             :base_type     :type/Text
                                                                             :database_type "X"})])))
                [copy-1 field-1] (insert! 1)
                [copy-w field-w] (insert! w)
                rename!   (fn [id table-name]
                            (t2/update! :model/Table :id id {:display_name table-name}))
                named     (fn [id]
                            (mdb/with-all-worktrees-scope
                              (t2/select-one-fn :display_name (t2/table-name :model/Table) :id id)))]
            (testing "premise: a row inserted in the scope of the copies of a worktree is a row of a copy of that worktree"
              (is (= {target nil, copy-1 1, copy-w w} (raw :model/Table :db_id db-id)))
              (is (= {target-field nil, field-1 1, field-w w} (raw :model/Field :table_id [:in [target copy-1 copy-w]]))))
            (testing "the stored-rows scope reads the rows that describe the warehouse, and no row of a copy"
              (is (= #{target} (mdb/with-stored-rows-scope (tables))))
              (is (= #{target-field} (mdb/with-stored-rows-scope (fields))))
              (is (= #{target} (mdb/with-worktree-scope w (mdb/with-stored-rows (tables)))))
              (is (= #{target-field} (mdb/with-worktree-scope w (mdb/with-stored-rows (fields))))))
            (testing "the scope of the copies of a worktree reads the rows of those copies, and no other"
              (is (= #{copy-1} (mdb/with-copy-rows-scope 1 (tables))))
              (is (= #{field-1} (mdb/with-copy-rows-scope 1 (fields))))
              (is (= #{copy-w} (mdb/with-copy-rows-scope w (tables))))
              (is (= #{field-w} (mdb/with-copy-rows-scope w (fields)))))
            (testing "outside both, a reader gets the Table, in the default worktree and in another"
              (is (= #{target} (tables)))
              (is (= #{target} (mdb/with-worktree-scope w (tables)))))
            (testing "code that reads stored rows inside the scope of the copies stays in it"
              (is (true? (mdb/with-copy-rows-scope w (mdb/copy-rows-scope?))))
              (is (false? (mdb/with-stored-rows-scope (mdb/copy-rows-scope?))))
              (is (= #{copy-w} (mdb/with-copy-rows-scope w (mdb/with-stored-rows (tables))))))
            (testing "an update by id changes a row only in the scope that reads it"
              (mdb/with-stored-rows-scope (rename! copy-w "stored"))
              (mdb/with-copy-rows-scope 1 (rename! copy-w "other worktree"))
              (mdb/with-copy-rows-scope w (rename! target "copies"))
              (is (not (contains? #{"stored" "other worktree"} (named copy-w))))
              (is (not= "copies" (named target)))
              (mdb/with-copy-rows-scope w (rename! copy-w "its worktree"))
              (mdb/with-stored-rows-scope (rename! target "stored"))
              (is (= "its worktree" (named copy-w)))
              (is (= "stored" (named target))))
            (testing "and so does a delete by id"
              (mdb/with-stored-rows-scope (t2/delete! :model/Field :id field-w))
              (mdb/with-copy-rows-scope 1 (t2/delete! :model/Field :id field-w))
              (mdb/with-copy-rows-scope w (t2/delete! :model/Field :id target-field))
              (is (= #{target-field field-1 field-w} (set (keys (raw :model/Field :table_id [:in [target copy-1 copy-w]])))))
              (mdb/with-copy-rows-scope w (t2/delete! :model/Field :id field-w))
              (is (= #{target-field field-1} (set (keys (raw :model/Field :table_id [:in [target copy-1 copy-w]]))))))
            (mdb/with-all-worktrees-scope
              (t2/delete! (t2/table-name :model/Table) :id [:in [copy-1 copy-w]]))))))))

(deftest shared-rows-read-the-same-through-the-views-test
  (testing "a Table and a Field with no linked remapping read through the views that show the copies as their stored
            rows, flags included"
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
                (with-copies-known true
                  (when (= :h2 (mdb/db-type))
                    (testing "premise: the default worktree reads the view that shows the copies"
                      (is (str/includes? (compiled-select mdb/default-worktree-scope model) "_COPIES\" AS "))))
                  (testing "in the default worktree"
                    (is (= stored (into {} (t2/select-one model :id id)))))
                  (testing "in another worktree"
                    (is (= stored (select-keys (mdb/with-worktree-scope worktree-id (t2/select-one model :id id))
                                               (keys stored))))))))))))))
