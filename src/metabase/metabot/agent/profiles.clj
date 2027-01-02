(ns metabase.metabot.agent.profiles
  "Profile configurations for different metabot use cases.
  Each profile defines model settings, iteration limits, and available tools.

  Tools are referenced as vars. Metadata on the var (`:tool-name`, `:schema`,
  `:capabilities`, etc.) describes the tool; the var itself is invoked to run it.
  `defenterprise` tools with `:ee-feature` metadata are filtered out at runtime
  when the feature is not available."
  (:require
   [malli.error :as me]
   [medley.core :as m]
   [metabase.api-scope.core :as api-scope]
   [metabase.api.common :as api]
   [metabase.metabot.agent.prompts :as prompts]
   [metabase.metabot.capabilities :as capabilities]
   [metabase.metabot.db :as metabot.db]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.tenant-settings :as tenant-settings]
   [metabase.metabot.tools :as tools]
   [metabase.metabot.tools.core :as tools.core]
   [metabase.metabot.tools.explorations :as tools.explorations]
   [metabase.metabot.tools.legacy :as tools.legacy]
   [metabase.premium-features.core :as premium-features]
   [metabase.search.entity-retrieval.core :as entity-retrieval]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(def ^:private tool-var-schema
  "Schema for one of a profile's tools.

  Either kind: a var whose value implements `metabase.metabot.tools.core/Tool`, or — until it is
  converted — a var with `:tool-name` and `:schema` in its metadata. A profile names both as vars,
  so converting a tool does not touch any profile."
  [:fn {:error/message (str "Expected a var holding a metabase.metabot.tools.core/Tool, "
                            "or a var with :tool-name and :schema metadata")}
   (fn [v]
     (and (var? v)
          (or (tools.legacy/legacy-tool? v)
              (satisfies? tools.core/Tool (deref v)))))])

(def ^:private *profiles
  "Map of profile-id to profile configuration"
  (atom {}))

(defn- validate-tool-var!
  "Validate that a var has the required tool metadata."
  [tool-var]
  (when-not (mr/validate tool-var-schema tool-var)
    (throw (ex-info "Invalid tool var: missing :tool-name or :schema metadata"
                    {:tool-var   tool-var
                     :metadata   (meta tool-var)
                     :errors     (me/humanize (mu/explain tool-var-schema tool-var))})))
  (when-let [required-scope (:scope (meta tool-var))]
    (when-not (api-scope/registered-scope? required-scope)
      (throw (ex-info (str "Tool has unregistered scope: " required-scope)
                      {:tool-var tool-var
                       :scope    required-scope}))))
  true)

(mu/defn register-profile! :- :nil
  "Register new profile configuration. An Enterprise module calls this from a namespace that its `init` namespace
  loads, to add a profile that only an EE build has.

  Each profile includes:
  - :name - Keyword identifier for the profile (e.g. :internal)
  - :prompt-template - Selmer template name from resources/metabot/prompts/system/
  - :prompt-resource - Instead of :prompt-template, the resource path of the Selmer template, for a profile that
    keeps its prompt with its own code. A profile has exactly one of the two.
  - :skill-dir - Optional resource directory of the profile's own markdown skills. Only this profile gets them
    (see [[skills/profile-skills]]). Lets a profile keep its prompt, skills and tools together.
  - :max-iterations - Maximum agent loop iterations
  - :tools - Vector of tool vars (e.g. #'tools/search-tool)
  - :always-on-skills - Optional vector of skill ids (keywords) whose bodies are inlined into this
    profile's system prompt instead of being loaded on demand via `load_skill`. Always-on is a
    per-profile decision: the same skill can be inlined here and on-demand elsewhere.
  - :skills? - Optional boolean (default true). When false, the profile opts out of the skills
    system entirely: no skill catalog, no always-on inlining, and `load_skill` is not injected —
    even if the profile's tools would otherwise match skills (e.g. `construct_notebook_query`). Use for
    specialized profiles that carry their own tool guidance and must not invite `load_skill` calls.
    Such a profile cannot have SQL-writing tools, since their dialect preload calls `load_skill`.
  - :terminal-tools - Optional set of tool-name strings whose **successful** call ends the agent
    turn for this profile. Lets a `:required-tool-call?` profile stop as soon as it produces its
    answer (e.g. `:sql` after `edit_sql_query`) instead of being forced to keep calling tools.
    Terminality is per-profile: the same tool is non-terminal in profiles that don't list it.
  - :system-prompt-context - Optional fn of the request context returning a map of extra,
    feature-specific system-prompt template vars (e.g. the explorations profile's formatted draft
    Research plan). Keeps feature context out of the generic agent — only the profiles that need it
    opt in.
  - :superusers-only? - Optional boolean (default false). When true, only a superuser can use the profile, whatever
    Metabot permissions the user has (see [[check-profile-access!]]).
  - :private-conversation? - Optional boolean (default false). When true, the profile runs only in a conversation
    that no other user can read, so its tool output stays with the user who asked (see [[check-profile-access!]]).
  - :required-permission - Optional Metabot permission (one of [[scope/perm-types]]) that must be
    `:yes`, next to `:permission/metabot`, for a user to use the profile (see [[check-profile-access!]]). The agent
    loop also tracks each turn under it.
  - :required-feature - Optional token feature. Without it, the instance refuses the profile as an unknown one
    (see [[profile-available?]]).
  - :eval-only? - Optional boolean (default false). When true, the profile may run only where
    [[metabot.settings/metabot-eval-profiles-enabled?]] is set; elsewhere it is refused as an unknown one (see
    [[profile-available?]]).
  - :usage-log? - Optional boolean (default true). When false, `ai_usage_log` holds no rows under the profile's id
    (see [[usage-logged-profile-ids]]).

  Tool vars are validated at registration time to ensure they have required metadata; any
  `:always-on-skills` are validated to refer to registered skills, and any `:terminal-tools` to
  refer to tools the profile actually exposes."
  [profile :- [:map {:closed true}
               [:name :keyword]
               [:prompt-template {:optional true} :string]
               [:prompt-resource {:optional true} :string]
               [:skill-dir {:optional true} :string]
               [:max-iterations :int]
               [:temperature {:optional true} [:maybe number?]]
               [:tools [:vector tool-var-schema]]
               [:always-on-skills {:optional true} [:vector :keyword]]
               [:skills? {:optional true} :boolean]
               [:required-tool-call? {:optional true} :boolean]
               [:terminal-tools {:optional true} [:set :string]]
               [:system-prompt-context {:optional true} [:fn ifn?]]
               [:superusers-only? {:optional true} :boolean]
               [:private-conversation? {:optional true} :boolean]
               [:required-permission {:optional true} (into [:enum] scope/perm-types)]
               [:required-feature {:optional true} :keyword]
               [:eval-only? {:optional true} :boolean]
               [:usage-log? {:optional true} :boolean]]]
  (let [own-skills    (some->> (:skill-dir profile) (skills/profile-skills (:name profile)))
        own-skill-ids (set (map :id own-skills))
        tool-vars     (:tools profile)
        ;; The declaration, not the var's metadata: a converted tool is a record held by a var and
        ;; carries no `:tool-name` meta, so reading meta made every converted tool in a profile
        ;; report `nil` and the second one look like a duplicate of the first.
        tool-name-seq (map #(:name (tools.legacy/declaration-of %)) tool-vars)
        tool-names    (set tool-name-seq)]
    (doseq [tool-var tool-vars]
      (validate-tool-var! tool-var))
    (when-not (apply distinct? tool-name-seq)
      (let [dups (->> (frequencies tool-name-seq)
                      (filter (fn [[_ cnt]] (< 1 cnt))))]
        (throw (ex-info "Duplicate tool names in profile" {:tool-names (map first dups)}))))
    (when-not (= 1 (count (keep profile [:prompt-template :prompt-resource])))
      (throw (ex-info "Profile needs exactly one of :prompt-template and :prompt-resource"
                      {:profile (:name profile)})))
    (when (and (false? (:skills? profile)) (seq (:always-on-skills profile)))
      (throw (ex-info "Profile disables skills but lists :always-on-skills"
                      {:profile (:name profile) :always-on-skills (:always-on-skills profile)})))
    (when (and (false? (:skills? profile)) (:skill-dir profile))
      (throw (ex-info "Profile disables skills but has a :skill-dir"
                      {:profile (:name profile) :skill-dir (:skill-dir profile)})))
    (when (and (false? (:skills? profile)) (some prompts/sql-generation-tool-names tool-names))
      (throw (ex-info "Profile disables skills but has SQL-writing tools, whose dialect preload calls load_skill"
                      {:profile (:name profile)})))
    ;; A profile can inline one of its own skills, which are not registered yet.
    (when-let [unknown (seq (remove #(or (own-skill-ids %) (skills/get-skill %)) (:always-on-skills profile)))]
      (throw (ex-info "Profile references unknown always-on skill ids"
                      {:profile (:name profile) :unknown-skill-ids unknown})))
    (when-let [unknown (seq (remove tool-names (:terminal-tools profile)))]
      (throw (ex-info "Profile lists terminal tools it does not expose"
                      {:profile (:name profile) :unknown-terminal-tools unknown})))
    ;; After every check, so a profile that fails one does not change the skill registry.
    (when own-skills
      (skills/register-profile-skills! (:name profile) own-skills)))
  (swap! *profiles assoc (:name profile) profile)
  nil)

(defn- embedding-system-prompt-context
  "Template vars for `embedding-next.selmer`. `in_host_app` is set by the API from the request's client
  header (see [[metabase.metabot.context/host-app-request?]]): true for the SDK, modular embedding and
  data apps, where no Metabase pages exist to hand off to; false for a full-app iframe embed, which
  keeps the hand-off to the SQL editor, dashboard builder and search."
  [context]
  {:in_host_app (boolean (:in_host_app context))})

;; Serves every embedded surface — the SDK `MetabotQuestion`, modular embedding, data apps, and full-app
;; iframe embeds — and has no SQL tools in any of them. The prompt decides per request whether there is
;; a Metabase UI around it to hand off to (see [[embedding-system-prompt-context]]).
;; TODO (Chris 2026-10-14) -- Offer run_query here once embedded Metabot has its own query execution setting,
;; and replace the embedded Metabot checks in `init-agent` and `run-query` with it.
;; Queries run as the signed-in user, so sandboxing and impersonation apply,
;; but the rows are the embedding customer's end users' data, and they go to the LLM provider.
;; An admin should be able to show results to their own staff without showing them in every embed.
(register-profile!
 {:name            :embedding_next
  :prompt-template "embedding-next.selmer"
  :max-iterations  20
  :system-prompt-context #'embedding-system-prompt-context
  :tools           [#'tools/nlq-search-tool
                    #'tools/read-resource-tool
                    #'tools/construct-notebook-query-tool
                    #'tools/create-chart-tool
                    #'tools/edit-chart-tool
                    #'tools/save-entity-tool]})

(def ^:private internal-tools
  [#'tools/search-tool
   #'tools/construct-notebook-query-tool
   #'tools/run-query-tool
   #'tools/run-dashboard-card-tool
   #'tools/read-resource-tool
   #'tools/create-sql-query-tool
   #'tools/edit-sql-query-tool
   #'tools/replace-sql-query-tool
   #'tools/edit-chart-tool
   #'tools/create-chart-tool
   #'tools/create-autogenerated-dashboard-tool
   #'tools/create-dashboard-subscription-tool
   #'tools/analyze-chart-tool
   #'tools/save-entity-tool
   #'tools/write-dashboard-tool])

(register-profile!
 {:name            :internal
  :prompt-template "internal.selmer"
  :max-iterations  20
  :tools           internal-tools})

;; :internal without the notebook query builder: the model writes a query with create_sql_query and reads it with
;; run_query. It measures how well the model answers in SQL. Values can still reach the model without SQL through
;; analyze_chart, for a chart the user is viewing, and through the field values read_resource returns.
;; The SQL tools keep their own checks, the write_sql_queries capability and the SQL execution setting.
;; Its run_query runs SQL only, and needs the scope Metabot's SQL permission grants, not the NLQ one, so a user with
;; only the SQL permission can read what they run. That is the one thing the profile grants that :internal doesn't.
(register-profile!
 {:name                :internal-sql
  :prompt-template     "internal.selmer"
  :max-iterations      20
  ;; This profile queries in SQL only.
  :required-permission :permission/metabot-sql-generation
  ;; It lets a user run SQL with only the SQL generation permission, which no other profile allows.
  :eval-only?          true
  :usage-log?          false
  :tools               (into []
                             ;; run_dashboard_card runs a card whether it holds SQL or not, so it has no place here
                             (comp (remove #{#'tools/construct-notebook-query-tool #'tools/run-dashboard-card-tool})
                                   (replace {#'tools/run-query-tool     #'tools/run-sql-query-tool
                                             #'tools/analyze-chart-tool #'tools/analyze-chart-sql-tool}))
                             internal-tools)})

;; SQL responses are rendered from tool results in the native port, so this
;; profile must always end with a tool call rather than free-form assistant text.
(register-profile!
 {:name                :sql
  :prompt-template     "sql-querying-only.selmer"
  :max-iterations      20
  :required-permission :permission/metabot-sql-generation
  :required-tool-call? true
  ;; The SQL editor is a focused, tool-heavy flow: this guidance is relevant on essentially every
  ;; turn, so inline it rather than make the model spend iterations loading it. Other profiles that
  ;; share the SQL tools (e.g. :internal) keep those skills on-demand by not listing them here. The
  ;; read-resource skill is for this profile only (its `profiles: [sql]` frontmatter).
  :always-on-skills    [:read-resource
                        :create-sql-query
                        :edit-sql-query
                        :replace-sql-query
                        :ask-for-sql-clarification]
  ;; Delivering SQL via one of these tools — or asking the user to clarify — IS the answer here, so a
  ;; successful call ends the turn rather than forcing more tool calls under :required-tool-call?.
  ;; Failed calls don't terminate, so the model can still self-correct. The same tools stay
  ;; non-terminal in other profiles.
  :terminal-tools      #{"create_sql_query" "edit_sql_query" "replace_sql_query"
                         "ask_for_sql_clarification"}
  :tools               [#'tools/sql-search-tool
                        #'tools/read-resource-tool
                        #'tools/list-snippets-tool
                        #'tools/get-snippet-details-tool
                        #'tools/create-sql-query-code-edit-tool
                        #'tools/edit-sql-query-tool
                        #'tools/replace-sql-query-tool
                        #'tools/ask-for-sql-clarification-tool]})

;; :nlq and :nlq-fallback are a pair selected by the library index's health (see [[get-profile]]): when the
;; library index can serve queries the agent discovers data through retrieve_library_entities; otherwise it
;; falls back to the general nlq search. They differ only in the discovery tool and the prompt that explains
;; it. The redirect keeps the external profile-id :nlq, so telemetry / recent-views / skills are unaffected.
(register-profile!
 {:name                :nlq
  :prompt-template     "natural-language-querying-only.selmer"
  :max-iterations      20
  :required-permission :permission/metabot-nlq
  :tools               [#'tools/retrieve-library-entities-tool
                        #'tools/read-resource-tool
                        #'tools/construct-notebook-query-tool
                        #'tools/run-query-tool
                        #'tools/create-chart-tool
                        #'tools/edit-chart-tool
                        #'tools/save-entity-tool
                        #'tools/write-dashboard-tool]})

(register-profile!
 {:name                :nlq-fallback
  :prompt-template     "natural-language-querying-fallback.selmer"
  :max-iterations      20
  ;; The same gate as :nlq, for a request that names this profile.
  :required-permission :permission/metabot-nlq
  ;; An :nlq request that this profile serves keeps the id `nlq` in `ai_usage_log`.
  :usage-log?          false
  :tools               [#'tools/nlq-search-tool
                        #'tools/read-resource-tool
                        #'tools/construct-notebook-query-tool
                        #'tools/run-query-tool
                        #'tools/create-chart-tool
                        #'tools/edit-chart-tool
                        #'tools/save-entity-tool
                        #'tools/write-dashboard-tool]})

(register-profile!
 {:name                :document-generate-content
  :prompt-template     "document-generate-content.selmer"
  :max-iterations      20
  :required-permission :permission/metabot-other-tools
  :required-tool-call? true
  ;; Producing a chart draft is the answer; a successful construct ends the turn (schema collection
  ;; is a non-terminal preparatory step). Failed constructs don't terminate, so the model retries.
  :terminal-tools      #{"document_construct_model_chart" "document_construct_sql_chart"}
  ;; `list_available_data_sources` lists only the models and metrics in the Metabot's scope. `read_resource` lets the
  ;; model find a database and its tables, for example for a SQL chart when the user mentioned no database.
  :tools               [#'tools/list-available-data-sources-tool
                        #'tools/read-resource-tool
                        #'tools/list-available-fields-tool
                        #'tools/get-field-values-tool
                        #'tools/document-schema-collect-tool
                        #'tools/document-construct-model-chart-tool
                        #'tools/document-construct-sql-chart-tool]})

(register-profile!
 {:name            :slackbot
  :prompt-template "slackbot.selmer"
  :max-iterations  20
  :tools           [#'tools/search-tool
                    #'tools/slackbot-construct-notebook-query-tool
                    #'tools/list-available-fields-tool
                    #'tools/get-field-values-tool
                    #'tools/static-viz-tool
                    #'tools/create-alert-tool
                    #'tools/slackbot-create-dashboard-subscription-tool]})

(register-profile!
 {:name                  :explorations
  :prompt-template       "explorations.selmer"
  :max-iterations        20
  :required-permission   :permission/metabot-nlq
  :temperature           0.3
  :system-prompt-context #'tools.explorations/research-plan-system-context
  :skills?               false
  :tools                 [#'tools/search-tool
                          #'tools/read-resource-tool
                          #'tools/list-research-metrics-tool
                          #'tools/get-research-candidates-tool
                          #'tools/add-research-groups-tool
                          #'tools/remove-from-research-plan-tool
                          #'tools/set-exploration-name-tool
                          #'tools/list-timelines-tool
                          #'tools/get-timeline-details-tool
                          #'tools/select-exploration-timelines-tool]})

(defn- filter-by-capabilities
  "Filter tools by user capabilities.
  Removes tools that require capabilities the user doesn't have.
  Capabilities from the API arrive as strings (e.g. \"permission:write_sql_queries\")
  while tool metadata uses keywords (e.g. :permission-write-sql-queries), so we
  normalize to keywords before comparing."
  [tools capabilities]
  (let [capabilities-set (capabilities/capability-set capabilities)]
    (filter (fn [tool]
              (every? capabilities-set
                      (:metabot/capabilities (tools.legacy/declaration-of tool))))
            tools)))

(defn- filter-by-scope
  "Filter tools by the current user's scope set.
  Removes tools whose declared `:scope` is not satisfied by `*current-user-scope*`.
  Tools that declare no scope pass through."
  [tools]
  (filter (fn [tool]
            (let [required-scope (:scope (tools.legacy/declaration-of tool))]
              (or (nil? required-scope)
                  (api-scope/scope-matches? scope/*current-user-scope* required-scope))))
          tools))

(defn- filter-by-tenant
  "Filter tools by the AI settings of the current user's tenant.
  Removes tools whose model-facing name is in the tenant's `:disabled_tools`."
  [tools]
  (let [disabled (set (:disabled_tools (tenant-settings/current-tenant-settings)))]
    (remove #(disabled (:name (tools.legacy/declaration-of %))) tools)))

(defn- tool-map
  "Create a map of model-facing tool name -> tool from a sequence of tools.

  A tool is a converted record or a var that is still the old shape; its declaration answers either
  way, which is why this no longer reads var metadata."
  [tools]
  (u/index-by #(:name (tools.legacy/declaration-of %)) tools))

;;; API

(defn- nlq-fallback?
  "Whether a :nlq request should be served the general-search fallback: true when the library index
  can't answer (not configured/licensed, or empty). Keeps data discovery working before the first reconcile
  and on OSS / unlicensed instances."
  [profile-id]
  (and (= profile-id :nlq)
       (not (entity-retrieval/entity-retrieval-available?))))

(defn profile-registered?
  "Whether a profile with `profile-id` is registered."
  [profile-id]
  (contains? @*profiles profile-id))

(mu/defn usage-logged-profile-ids :- [:set :keyword]
  "The ids of the registered profiles that `ai_usage_log` holds rows under: each one without `:usage-log? false`,
  Enterprise profiles included once their module has loaded."
  []
  (set (for [[id profile] @*profiles
             :when (:usage-log? profile true)]
         id)))

(mu/defn required-permission :- [:maybe :keyword]
  "The Metabot permission, next to `:permission/metabot`, that a user needs for the profile `profile-id`, or nil."
  [profile-id :- :keyword]
  (get-in @*profiles [profile-id :required-permission]))

(defn profile-available?
  "Whether `profile-id` is registered and may run on this instance.
  A profile with `:eval-only?` may run only where [[metabot.settings/metabot-eval-profiles-enabled?]] is set, and a
  profile with a `:required-feature` only where the token has that feature."
  [profile-id]
  (when-let [{:keys [eval-only? required-feature]} (get @*profiles profile-id)]
    (and (or (not eval-only?)
             (metabot.settings/metabot-eval-profiles-enabled?))
         (or (nil? required-feature)
             (premium-features/has-feature? required-feature)))))

;; It only asks the user a question, and the `:sql` profile needs it to end a turn when it has no SQL tool.
(def ^:private always-available-tool-names
  "The tools of profiles that [[tool-catalog]] leaves out."
  #{"ask_for_sql_clarification"})

(mu/defn tool-catalog :- [:sequential [:map {:closed true} [:name :string] [:description :string]]]
  "The tools that an admin can disable for a tenant, sorted by name. Each name is there once, also when several
  profiles have their own variant of the tool; the description is that of the variant in the first profile by name.
  The tools of profiles with `:superusers-only?` or `:eval-only?` are left out unless another profile has them."
  []
  (->> (vals @*profiles)
       (remove (some-fn :superusers-only? :eval-only?))
       (sort-by :name)
       (mapcat :tools)
       (map #(select-keys (tools.legacy/declaration-of %) [:name :description]))
       (m/distinct-by :name)
       (remove (comp always-available-tool-names :name))
       (sort-by :name)))

(defn- permission-denied
  "The 403 of [[check-profile-access!]], with `message`. Its error code makes the API send it as JSON, so the chat
  shows `message`."
  [message]
  (ex-info message {:status-code 403
                    :type        :metabot/permission-denied
                    :error-code  "permission_denied"}))

(mu/defn check-profile-access! :- :nil
  "Throw when the current user cannot use the profile `profile-id` with the Metabot permissions `perms`, in the
  conversation `conversation-id` (nil when the turn has no conversation):

  - a 400 when the profile is not available on this instance. It has the message of an unknown profile, so an
    eval-only profile refused here looks like one that does not exist;
  - a 403 when only a superuser can use the profile and the current user is not one;
  - a 403 when `perms` do not grant `:permission/metabot` or the profile's `:required-permission`;
  - a 403 when the profile has `:private-conversation?` and another user can read the conversation."
  [profile-id      :- :keyword
   perms           :- [:maybe :map]
   conversation-id :- [:maybe :string]]
  ;; A user can name any profile in a request, so this check is the gate, not the UI. The streaming API runs it in the
  ;; conversation lock before it saves a turn, and the agent loop runs it again.
  (when-not (profile-available? profile-id)
    (throw (ex-info (tru "Unknown profile") {:status-code 400 :profile-id profile-id})))
  (let [{:keys [superusers-only? required-permission private-conversation?]} (get @*profiles profile-id)]
    (when (and superusers-only? (not api/*is-superuser?*))
      (throw (permission-denied (tru "Only admins can use this assistant."))))
    (when-let [missing (scope/missing-permission perms required-permission)]
      (throw (permission-denied (if (= missing :permission/metabot)
                                  (tru "You do not have permission to use the AI assistant.")
                                  (tru "You do not have permission to use the {0} assistant." (name profile-id))))))
    ;; A superuser can post in the conversation of another user, and the owner reads each saved tool output.
    (when (and private-conversation?
               conversation-id
               api/*current-user-id*
               (metabot.db/conversation-open-to-others? conversation-id api/*current-user-id*))
      (throw (permission-denied
              (tru "This assistant works only in a conversation that nobody else can read. Start a new conversation.")))))
  nil)

(defn get-profile
  "Get profile configuration by profile-id keyword.
  The `:model` in the returned profile is resolved from the `llm-metabot-provider`
  setting at call time, so it always reflects the current admin configuration.

  A :nlq request whose library index can't serve queries is transparently served the :nlq-fallback
  profile's discovery tool and prompt (see [[nlq-fallback?]]); the profile's `:name` stays :nlq so
  telemetry, recent-views, and skill matching are unaffected."
  [profile-id]
  (if-let [profile (get @*profiles profile-id)]
    (let [profile (if (nlq-fallback? profile-id)
                    (if-let [fb (get @*profiles :nlq-fallback)]
                      (assoc profile :tools (:tools fb) :prompt-template (:prompt-template fb))
                      ;; The redirect target should always be registered; if it isn't, serve :nlq
                      ;; unredirected rather than a profile with nil tools/prompt.
                      (do (log/warn "nlq-fallback profile is not registered; serving :nlq unredirected")
                          profile))
                    profile)]
      (assoc profile :model (metabot.settings/llm-metabot-provider)))
    ;; An unregistered profile-id is a wiring bug; warn so it's diagnosable (callers handle the nil).
    (log/warnf "No metabot profile registered for %s" profile-id)))

(defn profile->tools
  "Tool registry for an ALREADY-RESOLVED profile, filtered by capabilities, `*current-user-scope*` and the tools that
  the current user's tenant disables.
  Returns a map of tool-name -> tool-var.
  Takes the resolved profile (not an id) so callers that also need the profile's prompt resolve it once via
  [[get-profile]] — its nlq availability redirect must be probed a single time, or the prompt and tools
  could disagree. `load_skill` is injected when the profile exposes any skills, or has a SQL-writing tool,
  whose dialect preload calls it. Profiles with `:skills? false` never get `load_skill`."
  [profile capabilities]
  (when profile
    (let [base     (-> profile
                       :tools
                       (filter-by-capabilities capabilities)
                       filter-by-scope
                       filter-by-tenant
                       tool-map)
          manifest (skills/build-skill-manifest profile (keys base) capabilities)]
      (cond-> base
        (and (not (false? (:skills? profile)))
             (or (seq (:catalog manifest))
                 (seq (:always-on manifest))
                 ;; The SQL dialect preload is a synthetic `load_skill` call (see `messages/dialect-preload`).
                 ;; A turn that can send it declares the tool, even with no skill to list.
                 (prompts/sql-generation-tools? base)))
        (assoc "load_skill" #'tools/load-skill-tool)))))

(defn get-tools-for-profile
  "Resolve a profile by id and return its capability/scope-filtered tool registry (see [[profile->tools]]).
  Convenience for callers that only need the tools; code that also needs the prompt should call
  [[get-profile]] once and pass the result to [[profile->tools]]."
  [profile-id capabilities]
  (profile->tools (get-profile profile-id) capabilities))
