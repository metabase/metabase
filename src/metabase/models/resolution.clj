(ns metabase.models.resolution
  (:require
   [clojure.string :as str]
   [metabase.classloader.core :as classloader]
   [metabase.config.core :as config]
   [methodical.core :as methodical]
   [toucan2.model :as t2.model]))

(def model->namespace
  "A map of known Toucan 2 models to the 'their' namespace -- the one that includes

    (derive <model> :metabase/model)

  and other important code that should be loaded for side effects (such as method implementations).

  Tests will check to make sure new models get included in this map."
  '{:model/Action                            metabase.actions.models
    :model/AgentApiCallLog                   metabase.agent-api.models.agent-api-call-log
    :model/AnalysisFinding                   metabase-enterprise.dependencies.models.analysis-finding
    :model/AnalysisFindingError              metabase-enterprise.dependencies.models.analysis-finding-error
    :model/AnalysisFindingStatus             metabase-enterprise.dependencies.models.analysis-finding-status
    :model/ActionTest                        metabase-enterprise.data-testing.models.action-test
    :model/ApiKey                            metabase.api-keys.models.api-key
    :model/ApiKeyUsageLog                    metabase.api-keys.models.api-key-usage-log
    :model/ApplicationPermissionsRevision    metabase.permissions.models.application-permissions-revision
    :model/AuditLog                          metabase.audit-app.models.audit-log
    :model/AuthIdentity metabase.auth-identity.models.auth-identity
    :model/BookmarkOrdering                  metabase.bookmarks.models.bookmark
    :model/CacheConfig                       metabase.cache.models.cache-config
    :model/Card                              metabase.queries.models.card
    :model/CardTest                          metabase-enterprise.data-testing.models.card-test
    :model/CardBookmark                      metabase.bookmarks.models.bookmark
    :model/CardFavorite                      metabase.queries.models.report-cardfavorite
    :model/CardLabel                         metabase.queries.models.card-label
    :model/ChangeLog                         metabase.change-log.models.change-log
    :model/Channel                           metabase.channel.models.channel
    :model/ChannelTemplate                   metabase.channel.models.channel
    :model/CloudMigration                    metabase.cloud-migration.models.cloud-migration
    :model/Collection                        metabase.collections.models.collection
    :model/CollectionBookmark                metabase.bookmarks.models.bookmark
    :model/CollectionPermissionGraphRevision metabase.permissions.models.collection-permission-graph-revision
    :model/Comment                           metabase.comments.models.comment
    :model/CommentReaction                   metabase.comments.models.comment-reaction
    :model/ConnectionImpersonation           metabase-enterprise.impersonation.models
    :model/ContentDiagnosticsFinding         metabase-enterprise.content-diagnostics.models.finding
    :model/ContentTranslation                metabase.content-translation.models
    :model/CustomVizPlugin                   metabase-enterprise.custom-viz-plugin.models.custom-viz-plugin
    :model/DataApp                           metabase-enterprise.data-apps.models.data-app
    :model/Dashboard                         metabase.dashboards.models.dashboard
    :model/DashboardBookmark                 metabase.bookmarks.models.bookmark
    :model/DashboardCard                     metabase.dashboards.models.dashboard-card
    :model/DashboardCardSeries               metabase.dashboards.models.dashboard-card-series
    :model/DashboardFavorite                 metabase.dashboards.models.dashboard-favorite
    :model/DashboardTab                      metabase.dashboards.models.dashboard-tab
    :model/DataPermissions                   metabase.permissions.models.data-permissions
    :model/DataTestRun                       metabase-enterprise.data-testing.models.data-test-run
    :model/Database                          metabase.warehouses.models.database
    :model/DatabaseInternals                 metabase.warehouse-schema.models.database-internals
    :model/DatabaseRouter                    metabase-enterprise.database-routing.models
    :model/Dependency                        metabase-enterprise.dependencies.models.dependency
    :model/DependencyStatus                  metabase-enterprise.dependencies.models.dependency-status
    :model/Dimension                         metabase.warehouse-schema.models.dimension
    :model/Document                          metabase.documents.models.document
    :model/DocumentBookmark                  metabase.bookmarks.models.bookmark
    :model/EmbeddingSdkReact18Host           metabase.embedding.models.sdk-react-18-host
    :model/EmbeddingTheme                    metabase.embedding.models.theme
    :model/Exploration                       metabase.explorations.models.exploration
    :model/ExplorationBlock                  metabase.explorations.models.exploration-block
    :model/ExplorationBookmark               metabase.bookmarks.models.bookmark
    :model/ExplorationPage                   metabase.explorations.models.exploration-page
    :model/ExplorationQuery                  metabase.explorations.models.exploration-query
    :model/ExplorationQueryResult            metabase.explorations.models.exploration-query-result
    :model/ExplorationThread                 metabase.explorations.models.exploration-thread
    :model/ExplorationThreadTimeline         metabase.explorations.models.exploration-thread-timeline
    :model/Field                             metabase.warehouse-schema.models.field
    :model/FieldInternals                    metabase.warehouse-schema.models.database-internals
    :model/FieldUserSettings                 metabase.warehouse-schema.models.field-user-settings
    :model/TableUserSettings                 metabase.warehouse-schema.models.table-user-settings
    :model/FieldValues                       metabase.warehouse-schema.models.field-values
    :model/Glossary                          metabase.glossary.models.glossary
    :model/Sandbox                           metabase-enterprise.sandbox.models.sandbox
    :model/ImplicitAction                    metabase.actions.models
    :model/ImpersonationQueryCache           metabase-enterprise.impersonation.models.impersonation-query-cache
    :model/LoginHistory                      metabase.login-history.models.login-history
    :model/McpFeedback                       metabase.mcp.models.mcp-feedback
    :model/McpGroupPermission                metabase.mcp.models.mcp-group-permission
    :model/McpQueryHandle                    metabase.mcp.models.mcp-query-handle
    :model/McpSessionLog                     metabase.mcp.models.mcp-session-log
    :model/McpToolCallLog                    metabase.mcp.models.mcp-tool-call-log
    :model/Measure                           metabase.measures.models.measure
    :model/MeasureTest                       metabase-enterprise.data-testing.models.measure-test
    :model/MetadataSyncHashCache             metabase.sync.models.metadata-sync-hash-cache
    :model/MetadataSyncMergedHash            metabase.sync.models.metadata-sync-merged-hash
    :model/TableIndex                        metabase.indexes.models.table-index
    :model/Metabot                           metabase.metabot.models.metabot
    :model/MetabotConversation               metabase.metabot.models.metabot-conversation
    :model/MetabotFeedback                   metabase.metabot.models.metabot-feedback
    :model/MetabotMessage                    metabase.metabot.models.metabot-message
    :model/MetabotSourceFeedback             metabase.metabot.models.metabot-source-feedback
    :model/MetabotUsedTable                  metabase.metabot.models.metabot-used-table
    :model/MetabotLlmCall                    metabase.metabot.models.metabot-llm-call
    :model/MetabotToolCall                   metabase.metabot.models.metabot-tool-call
    :model/AiUsageLog                        metabase.metabot.models.ai-usage-log
    :model/DataComplexityScore               metabase-enterprise.data-complexity-score.models.data-complexity-score
    :model/MetabotGroupLimit                 metabase-enterprise.metabot.models.metabot-group-limit
    :model/MetabotInstanceLimit              metabase-enterprise.metabot.models.metabot-instance-limit
    :model/MetabotPermissions                metabase-enterprise.metabot.models.metabot-permissions
    :model/MetabotPrompt                     metabase.metabot.models.metabot-prompt
    :model/MetabotPromptSnapshot             metabase.metabot.models.metabot-prompt-snapshot
    :model/ModelIndex                        metabase.indexed-entities.models.model-index
    :model/ModelIndexValue                   metabase.indexed-entities.models.model-index
    :model/ModerationReview                  metabase.content-verification.models.moderation-review
    :model/NativeQuerySnippet                metabase.native-query-snippets.models.native-query-snippet
    :model/Notification                      metabase.notification.models
    :model/OAuthAccessToken                  metabase.oauth-server.models.oauth-access-token
    :model/OAuthAuthorizationCode            metabase.oauth-server.models.oauth-authorization-code
    :model/OAuthClient                       metabase.oauth-server.models.oauth-client
    :model/OAuthClientEvent                  metabase.oauth-server.models.oauth-client-event
    :model/OAuthRefreshToken                 metabase.oauth-server.models.oauth-refresh-token
    :model/OsiAiContext                      metabase.osi.models.osi-ai-context
    :model/NotificationCard                  metabase.notification.models
    :model/NotificationHandler               metabase.notification.models
    :model/NotificationRecipient             metabase.notification.models
    :model/NotificationSubscription          metabase.notification.models
    :model/ParameterCard                     metabase.queries.models.parameter-card
    :model/PermissionPreviewSession          metabase.session.models.permission-preview-session
    :model/Permissions                       metabase.permissions.models.permissions
    :model/PermissionsGroup                  metabase.permissions.models.permissions-group
    :model/PermissionsGroupMembership        metabase.permissions.models.permissions-group-membership
    :model/PermissionsRevision               metabase.permissions.models.permissions-revision
    :model/PersistedInfo                     metabase.model-persistence.models.persisted-info
    :model/PremiumFeaturesCache              metabase.premium-features.models.premium-features-cache
    :model/PythonLibrary                     metabase-enterprise.transforms-python.models.python-library
    :model/Pulse                             metabase.pulse.models.pulse
    :model/PulseCard                         metabase.pulse.models.pulse-card
    :model/PulseChannel                      metabase.pulse.models.pulse-channel
    :model/PulseChannelRecipient             metabase.pulse.models.pulse-channel-recipient
    :model/Query                             metabase.queries.models.query
    :model/QueryAction                       metabase.actions.models
    :model/QueryCache                        metabase.cache.models.query-cache
    :model/QueryExecution                    metabase.queries.models.query-execution
    :model/QueryField                        metabase.queries.models.query-field
    :model/QueryTable                        metabase.queries.models.query-table
    :model/RecentViews                       metabase.activity-feed.models.recent-views
    :model/RemoteSyncObject                  metabase-enterprise.dependencies.models.remote-sync-object
    :model/RemoteSyncTask                    metabase-enterprise.remote-sync.models.remote-sync-task
    :model/RemoteSyncWorktree                metabase-enterprise.remote-sync.models.remote-sync-worktree
    :model/RemoteSyncWorktreeUser            metabase-enterprise.remote-sync.models.remote-sync-worktree-user
    :model/ReplacementRun                    metabase-enterprise.replacement.models.replacement-run
    :model/ResultMetadataStatus              metabase-enterprise.dependencies.models.result-metadata-status
    :model/Revision                          metabase.revisions.models.revision
    :model/SearchIndexMetadata               metabase.search.models.search-index-metadata
    :model/Secret                            metabase.secrets.models.secret
    :model/SecurityAdvisory                  metabase-enterprise.security-center.models.security-advisory
    :model/Segment                           metabase.segments.models.segment
    :model/SegmentTest                       metabase-enterprise.data-testing.models.segment-test
    :model/SemanticSearchTokenTracking       metabase-enterprise.search.semantic.models.token-tracking
    :model/Session                           metabase.session.models.session
    :model/Setting                           metabase.settings.models.setting
    :model/SqlParsingShadowDifference       metabase.sql-tools.models.sql-parsing-shadow-difference
    :model/SsoRelayState                     metabase-enterprise.sso.models.relay-state
    :model/StoredResult                      metabase.queries.models.stored-result
    :model/StoredResultUse                   metabase.queries.models.stored-result-use
    :model/SupportAccessGrantLog metabase-enterprise.support-access-grants.models.support-access-grant-log
    :model/Table                             metabase.warehouse-schema.models.table
    :model/TableConstraint                   metabase.warehouse-schema.models.table-constraint
    :model/TableInternals                    metabase.warehouse-schema.models.database-internals
    :model/TableRemapping                    metabase-enterprise.workspaces.models.table-remapping
    :model/TaskHistory                       metabase.task-history.models.task-history
    :model/TaskRun                           metabase.task-history.models.task-run
    :model/Tenant                            metabase-enterprise.tenants.models
    :model/TestFixture                       metabase-enterprise.data-testing.models.test-fixture
    :model/TestSuite                         metabase-enterprise.data-testing.models.test-suite
    :model/TestSuiteMember                   metabase-enterprise.data-testing.models.test-suite
    :model/TestSuiteRun                      metabase-enterprise.data-testing.models.test-suite-run
    :model/Timeline                          metabase.timeline.models.timeline
    :model/TimelineEvent                     metabase.timeline.models.timeline-event
    :model/Transform                         metabase.transforms.models.transform
    :model/TransformDagRun                   metabase.transforms.models.dag-run
    :model/TransformJob                      metabase.transforms.models.transform-job
    :model/TransformJobRun                   metabase.transforms.models.job-run
    :model/TransformJobTransformTag          metabase.transforms.models.transform-job-transform-tag
    :model/TransformRun                      metabase.transforms.models.transform-run
    :model/TransformRunCancelation           metabase.transforms.models.transform-run-cancelation
    :model/TransformTag                      metabase.transforms.models.transform-tag
    :model/TransformTest                     metabase-enterprise.data-testing.models
    :model/TransformTransformTag             metabase.transforms.models.transform-transform-tag
    :model/Undo                              metabase-enterprise.action-v2.models.undo
    :model/SourceDimensionDaily              metabase.usage-metadata.models.source-dimension-daily
    :model/SourceDimensionProfileDaily       metabase.usage-metadata.models.source-dimension-profile-daily
    :model/SourceMetricDaily                 metabase.usage-metadata.models.source-metric-daily
    :model/SourceSegmentCompositeDaily       metabase.usage-metadata.models.source-segment-composite-daily
    :model/SourceSegmentDaily                metabase.usage-metadata.models.source-segment-daily
    :model/User                              metabase.users.models.user
    :model/UserKeyValue                      metabase.user-key-value.models.user-key-value
    :model/UserParameterValue                metabase.users.models.user-parameter-value
    :model/ViewLog                           metabase.view-log.models.view-log
    :model/Workspace                         metabase-enterprise.workspaces.models.workspace
    :model/WorkspaceDatabase                 metabase-enterprise.workspaces.models.workspace-database})

;;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!
;;; !!                                                                                                !!
;;; !!                 DO NOT ADD ANY MORE MODEL NAMESPACES UNDER `metabase.models.*`                 !!
;;; !!                                                                                                !!
;;; !!   Please read https://metaboat.slack.com/archives/CKZEMT1MJ/p1738972144181069 for more info    !!
;;; !!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!!

(defn- require-model-namespace
  "Require the namespace `nspace` of a model. The registry selects the namespace dynamically, so this uses
  [[classloader/require]] for thread safety."
  [nspace]
  #_{:clj-kondo/ignore [:metabase/modules]}
  (classloader/require nspace))

(methodical/defmethod t2.model/resolve-model :before :default
  "Ensure the namespace for given model is loaded. This is a safety mechanism as we are moving to toucan2 and we don't
  need to require the model namespaces in order to use it."
  [x]
  (when (keyword? x)
    ;; Always require the model's namespace when we know it. It is fast, and there can be race conditions between
    ;; before side effects like `deftransforms` and `define-before-insert` have run
    (when-let [nspace (get model->namespace x)]
      (require-model-namespace nspace)))
  x)

(methodical/defmethod t2.model/resolve-model :around clojure.lang.Symbol
  "Handle models named by simple symbols e.g. `'User`."
  [symb]
  (or
   (when (simple-symbol? symb)
     (let [metabase-models-keyword (keyword "model" (name symb))]
       (t2.model/resolve-model metabase-models-keyword)))
   (next-method symb)))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *table-name-resolved* false)

(methodical/defmethod t2.model/table-name :around :default
  "Toucan 2 table-name by default does not do model resolution. Since we do a lot of dynamic model resolution, wrap it
  and resolve keywords if needed."
  [model]
  (if (or (not (keyword? model))
          *table-name-resolved*)
    (next-method model)
    (binding [*table-name-resolved* true]
      ;; loading the model namespace by calling `resolve-model` can add a new implementation to `table-name`, and
      ;; apparently we need to refer back to the var to pick up the updated multimethod.
      (#'t2.model/table-name (t2.model/resolve-model model)))))

(defn load-all-models!
  "Require the namespace of every known model, skipping the enterprise ones unless the build has them."
  []
  (doseq [nspace (distinct (vals model->namespace))
          :when  (or config/ee-available? (not (str/starts-with? (str nspace) "metabase-enterprise")))]
    (require-model-namespace nspace)))

(defn spec-entries-by-name
  "The entries that the methods of the multimethod `spec-multifn`, which dispatches on a model, define as `{name [model
  entry]}` after loading every model namespace, where `spec->entries` (by default `identity`) turns a model's spec into
  a map from name to entry; throws when two models define the same name."
  ([spec-multifn]
   (spec-entries-by-name spec-multifn identity))
  ([spec-multifn spec->entries]
   (load-all-models!)
   (reduce (fn [acc [model method]]
             (reduce-kv (fn [acc entry-name entry]
                          (when-let [[other] (get acc entry-name)]
                            (throw (ex-info (str "Two models define " (pr-str entry-name))
                                            {:name entry-name :models [other model]})))
                          (assoc acc entry-name [model entry]))
                        acc
                        (spec->entries (method model))))
           {}
           (dissoc (methods spec-multifn) :default))))
