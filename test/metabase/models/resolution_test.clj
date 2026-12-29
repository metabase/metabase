(ns metabase.models.resolution-test
  (:require
   [clojure.set :as set]
   [clojure.string :as str]
   [clojure.test :refer :all]
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [metabase.models.resolution :as models.resolution]
   [metabase.serialization.core :as serialization]
   [metabase.test :as mt]
   [toucan2.core :as t2]))

(deftest ^:parallel table-name-resolution-test
  (testing "table name should do model resolution"
    (is (= :core_session
           (t2/table-name :model/Session)))))

(defn- load-every-metabase-namespace
  "Load all Metabase namespaces so we can make sure all models are accounted for in the map."
  []
  ;; Use the model->namespace map which already contains all the model namespaces we need to load.
  (doseq [[_model nspace] models.resolution/model->namespace
          :when (or config/ee-available? (not (str/starts-with? (str nspace) "metabase-enterprise")))]
    ;; classloader/require for thread safety
    (classloader/require nspace)))

(deftest all-models-are-accounted-for-test
  (load-every-metabase-namespace)
  (doseq [model (descendants :metabase/model)
          :when (= (namespace model) "model")]
    (testing model
      (is (models.resolution/model->namespace model)
          (format "%s should have a mapping for %s" `models.resolution/model->namespace model)))))

(deftest all-entries-are-valid-test
  (doseq [[model nspace] models.resolution/model->namespace
          :when (or config/ee-available?
                    (not (str/starts-with? nspace "metabase-enterprise")))]
    (testing model
      (let [e (try
                (classloader/require nspace)
                (catch Throwable e
                  e))]
        (is (not e)
            (format "%s has an invalid namespace mapping (there was an error loading %s)" model nspace)))
      (is (isa? model :metabase/model)
          (format "%s should be a descendant of :metabase/model" model)))))

(deftest ^:parallel symbol-resolution-test
  (is (= :model/User
         (t2/resolve-model 'User))))

(deftest resolve-model-requires-namespace-even-when-already-derived-test
  (testing (str "resolve-model must ensure a model's namespace is loaded even when the model is already derived as "
                ":metabase/model. The derivation is established partway through a model namespace's load (before its "
                "deftransforms / define-before-insert side effects), so short-circuiting on it let concurrent "
                "first-access on another thread use the model before its transforms were registered.")
    (let [required (atom [])]
      (mt/with-dynamic-fn-redefs [classloader/require (fn [& args] (swap! required into args))]
        (t2/resolve-model :model/QueryExecution))
      (is (contains? (set @required) 'metabase.queries.models.query-execution)))))

(deftest resolve-model-ignores-unknown-model-keywords-test
  (testing "resolve-model does not attempt to require a namespace for a `model`-namespaced keyword that is not a known model"
    (let [required (atom [])]
      (mt/with-dynamic-fn-redefs [classloader/require (fn [& args] (swap! required into args))]
        (t2/resolve-model :model/DefinitelyNotARealModel))
      (is (empty? @required)
          "should not call classloader/require (which would blow up on a nil namespace) for unknown models"))))

(def ^:private unserialized-models
  "The models that serialization does not export, so that leaving one out is a decision."
  #{:model/AgentApiCallLog
    :model/AiUsageLog
    :model/AnalysisFinding
    :model/AnalysisFindingError
    :model/AnalysisFindingStatus
    :model/ApiKey
    :model/ApiKeyUsageLog
    :model/ApplicationPermissionsRevision
    :model/AuditLog
    :model/AuthIdentity
    :model/BookmarkOrdering
    :model/CacheConfig
    :model/CardBookmark
    :model/CardFavorite
    :model/CardLabel
    :model/ChangeLog
    :model/ChannelTemplate
    :model/CloudMigration
    :model/CollectionBookmark
    :model/CollectionPermissionGraphRevision
    :model/Comment
    :model/CommentReaction
    :model/ConnectionImpersonation
    :model/ContentDiagnosticsFinding
    :model/ContentTranslation
    :model/DashboardBookmark
    :model/DashboardFavorite
    :model/DataComplexityScore
    :model/DataPermissions
    :model/DataTestRun
    :model/DatabaseRouter
    :model/Dependency
    :model/DependencyStatus
    :model/DocumentBookmark
    :model/EmbeddingSdkReact18Host
    :model/Exploration
    :model/ExplorationBlock
    :model/ExplorationBookmark
    :model/ExplorationPage
    :model/ExplorationQuery
    :model/ExplorationQueryResult
    :model/ExplorationThread
    :model/ExplorationThreadTimeline
    :model/ImpersonationQueryCache
    :model/LoginHistory
    :model/McpFeedback
    :model/McpGroupPermission
    :model/McpQueryHandle
    :model/McpSessionLog
    :model/McpToolCallLog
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
    :model/MetadataSyncHashCache
    :model/MetadataSyncMergedHash
    :model/ModelIndex
    :model/ModelIndexValue
    :model/ModerationReview
    :model/Notification
    :model/NotificationCard
    :model/NotificationHandler
    :model/NotificationRecipient
    :model/NotificationSubscription
    :model/OAuthAccessToken
    :model/OAuthAuthorizationCode
    :model/OAuthClient
    :model/OAuthClientEvent
    :model/OAuthRefreshToken
    :model/ParameterCard
    :model/PermissionPreviewSession
    :model/Permissions
    :model/PermissionsGroup
    :model/PermissionsGroupMembership
    :model/PermissionsRevision
    :model/PersistedInfo
    :model/PremiumFeaturesCache
    :model/Pulse
    :model/PulseCard
    :model/PulseChannel
    :model/PulseChannelRecipient
    :model/Query
    :model/QueryCache
    :model/QueryExecution
    :model/QueryField
    :model/QueryTable
    :model/RecentViews
    :model/RemoteSyncObject
    :model/RemoteSyncTask
    :model/RemoteSyncWorktree
    :model/RemoteSyncWorktreeUser
    :model/ReplacementRun
    :model/ResultMetadataStatus
    :model/Revision
    :model/Sandbox
    :model/SearchIndexMetadata
    :model/Secret
    :model/SecurityAdvisory
    :model/SemanticSearchTokenTracking
    :model/Session
    :model/SourceDimensionDaily
    :model/SourceDimensionProfileDaily
    :model/SourceMetricDaily
    :model/SourceSegmentCompositeDaily
    :model/SourceSegmentDaily
    :model/SqlParsingShadowDifference
    :model/SsoRelayState
    :model/StoredResult
    :model/StoredResultUse
    :model/SupportAccessGrantLog
    :model/TableRemapping
    :model/TaskHistory
    :model/TaskRun
    :model/Tenant
    :model/TestSuiteRun
    :model/TransformDagRun
    :model/TransformJobRun
    :model/TransformRun
    :model/TransformRunCancelation
    :model/Undo
    :model/User
    :model/UserKeyValue
    :model/UserParameterValue
    :model/ViewLog
    :model/Workspace
    :model/WorkspaceDatabase})

(deftest every-model-is-serialized-or-not-by-choice-test
  (load-every-metabase-namespace)
  (let [models     (into (sorted-set) (filter #(isa? % :metabase/model)) (keys models.resolution/model->namespace))
        serialized (into (sorted-set) (filter models) (keys (methods serialization/spec)))]
    (testing "a model without a serialization spec is listed as unserialized: give a new model a spec or list it"
      (is (= #{} (set/difference models serialized unserialized-models))))
    (testing "a model with a serialization spec is not listed as unserialized"
      (is (= #{} (set/intersection serialized unserialized-models))))
    (testing "every listed model exists"
      (is (= #{} (set/difference unserialized-models (set (keys models.resolution/model->namespace))))))))
