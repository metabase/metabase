(ns metabase.metabot.agent.prompts
  "System for loading and rendering prompt templates using Selmer.

  Handles:
  - System prompt templates from resources/metabot/prompts/system/, or from the resource path that a
    profile's `:prompt-resource` names
  - Template rendering with context variables
  - Template caching for performance

  SQL dialect bodies are owned by `metabase.metabot.skills` (loaded as on-demand skills), not
  here."
  (:require
   [clojure.java.io :as io]
   [medley.core :as m]
   [metabase.appearance.core :as appearance]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.settings :as metabot.settings]
   [metabase.metabot.skills :as skills]
   [metabase.metabot.util :as metabot.u]
   [metabase.util.log :as log]
   [selmer.parser :as selmer]))

(set! *warn-on-reflection* true)

;; Kept local rather than required from metabase.metabot.tools to avoid a prompts->tools cycle;
;; mirrors the SQL entries in metabase.metabot.tools/query-generation-tool-names.
(def sql-generation-tool-names
  "SQL-writing tools.
  Their presence in the capability-filtered tool set — not the `:permission/metabot-sql-generation`
  permission alone — is what lets the model write SQL, since they're gated by the
  `permission:write_sql_queries` capability."
  #{"create_sql_query" "edit_sql_query" "replace_sql_query"})

(defn sql-generation-tools?
  "True when the active tool registry `tools` (name -> tool) contains a SQL-writing tool. The prompt's
  SQL guidance and the message stream's SQL dialect preload both gate on this, so a profile that cannot
  write SQL is never told how to."
  [tools]
  (boolean (some sql-generation-tool-names (keys tools))))

;;; Template Loading

(defn- load-resource
  "Load a resource file as a string."
  [resource-path]
  (when-let [resource (io/resource resource-path)]
    (slurp resource)))

(defn- load-resource-prompt-template
  "Load a system prompt template from the resource path `resource-path`. A profile that keeps its prompt with its own
  code names that path in `:prompt-resource`."
  [resource-path]
  (or (load-resource resource-path)
      (do
        (log/warn "System prompt template not found:" resource-path)
        nil)))

(defn load-system-prompt-template
  "Load a system prompt template from resources/metabot/prompts/system/.

  Example: (load-system-prompt-template \"internal.selmer\")"
  [template-name]
  (load-resource-prompt-template (str "metabot/prompts/system/" template-name)))

(defn load-llm-shape-template
  "Load the LLM-shape (output-side XML) template from resources/metabot/prompts/."
  [template-name]
  (let [path (str "metabot/prompts/" template-name)]
    (or (load-resource path)
        (do
          (log/warn "LLM-shape template not found:" path)
          nil))))

;;; Template Rendering

(defn render-system-prompt
  "Render a system prompt template with context variables using Selmer.

  Parameters:
  - template: Template string (from load-system-prompt-template)
  - context: Map of template variables"
  [template context]
  (try
    (selmer/render template context)
    (catch Exception e
      (log/errorf "Error rendering system prompt template: %s" (ex-message e))
      ;; Return template as-is on error
      template)))

;;; Template Caching

(def ^:private template-cache
  "In-memory cache for loaded templates.
  Map of resource-path -> {:template string :loaded-at instant}"
  (atom {}))

(defn- cache-key
  "Generate cache key for a template."
  [resource-type resource-name]
  (str resource-type ":" resource-name))

(defn cached-load-template
  "Load template with caching. Cache is simple in-memory map.

  In development, you can clear the cache to reload templates:
  (reset! metabot.agent.prompts/template-cache {})"
  [resource-type resource-name loader-fn]
  (let [key (cache-key resource-type resource-name)]
    (or (get @template-cache key)
        (when-let [template (loader-fn resource-name)]
          (let [entry {:template template
                       :loaded-at (java.time.Instant/now)}]
            (swap! template-cache assoc key entry)
            entry)))))

(defn get-cached-system-prompt
  "Get system prompt template from cache or load it.
  Returns template string or nil."
  [template-name]
  (:template (cached-load-template "system" template-name load-system-prompt-template)))

(defn- get-cached-resource-prompt
  "Get the system prompt template at `resource-path` from cache or load it.
  Returns template string or nil."
  [resource-path]
  (:template (cached-load-template "resource" resource-path load-resource-prompt-template)))

(defn get-cached-llm-shape-template
  "Get the LLM-shape (output-side XML) template from cache or load it."
  []
  (:template (cached-load-template "llm-shape"
                                   "llm_shape.selmer"
                                   load-llm-shape-template)))

(defn get-cached-message-injection-template
  "Get the message injection template from cache or load it."
  []
  (:template (cached-load-template "message-injection"
                                   "message_injection.selmer"
                                   load-llm-shape-template)))

(defn clear-cache!
  "Clear the template cache. Useful for development/testing."
  []
  (reset! template-cache {}))

;;; High-Level API

(def instance-variables
  "The system prompt variables whose value is text of the instance or of the request, not text that Metabase ships:
  the Metabot's name, the application name, the admin's custom instructions and the research plan of an exploration.
  The prompt fingerprint leaves them out, so that it identifies the template (see
  [[metabase.metabot.agent.prompt-fingerprint]])."
  {:metabot-name        :metabot_name
   :application-name    :application_name
   :custom-instructions :custom_instructions
   :research-plan       :research_plan})

(defn system-prompt-inputs
  "The inputs of a system prompt: `{:template-name ... :template ... :variables ...}`. `:template` is nil when no
  template has that name. The settings are read here, once, so that every rendering of these inputs holds the same
  values (see [[render-system-prompt-inputs]]).

  Parameters:
  - profile: Profile map with a :prompt-template or :prompt-resource key
  - context: Template context map. Its keys are passed through to the template as-is. Profiles contribute
    feature-specific vars through this map via their :system-prompt-context hook — this fn does not
    name any feature-specific key.
  - tools: Tool registry map (name -> tool def/var)
  - capabilities: Sequence of capability strings/keywords for the request, used to
    gate which skills appear in the manifest."
  [{:keys [prompt-template prompt-resource] :as profile} context tools capabilities]
  (let [template-name (or prompt-resource prompt-template "internal.selmer")
        template      (if prompt-resource
                        (get-cached-resource-prompt prompt-resource)
                        (get-cached-system-prompt template-name))]
    {:template-name template-name
     :template      template
     :variables
     (if-not template
       {:metabot_name     (metabot.settings/metabot-name)
        :application_name (appearance/application-name)}
       (let [{:keys [always-on catalog]} (skills/build-skill-manifest profile (keys tools) capabilities)
             perms                (or scope/*current-user-metabot-permissions*
                                      scope/perm-type-defaults)
             ;; The SQL guidance tells the model to load SQL skills and use the SQL tools, so gate it
             ;; on those tools actually being active — the permission can be `:yes` while the request
             ;; lacks the `permission:write_sql_queries` capability that registers them.
             has-sql?             (and (= :yes (:permission/metabot-sql-generation perms))
                                       (sql-generation-tools? tools))
             has-nlq?             (= :yes (:permission/metabot-nlq perms))
             ;; The NLQ permission does not by itself give the model the notebook builder (:internal-sql omits
             ;; it), so guidance that names the builder needs the tool too, as the SQL guidance does.
             has-notebook?        (and has-nlq? (contains? tools "construct_notebook_query"))
             has-sql-execution?   (and (contains? tools "run_query")
                                       has-sql?
                                       (scope/sql-execution-allowed?))
             template-context     {:metabot_name              (metabot.settings/metabot-name)
                                   :application_name          (appearance/application-name)
                                   :show_metabase_links       (appearance/show-metabase-links)
                                   ;; `not-empty` so an empty catalog is nil (falsy) — Selmer treats
                                   ;; an empty vector as truthy, which would render the "# Available
                                   ;; skills … load the skill(s) you need" header with nothing to
                                   ;; load, nudging the model into pointless `load_skill` calls.
                                   :skill_catalog            (not-empty catalog)
                                   :skill_always_on          (mapv :body always-on)
                                   :has_sql_generation       has-sql?
                                   :has_nlq                  has-nlq?
                                   :has_notebook_query       has-notebook?
                                   :has_query_tools          (or has-sql? has-notebook?)
                                   :has_other_tools          (= :yes (:permission/metabot-other-tools perms))
                                   :has_dashboard_write      (contains? tools "write_dashboard")
                                   ;; run_query reads values only from a query the model can build and run: a
                                   ;; notebook query, or SQL where run_query may run it.
                                   :has_query_execution      (and (contains? tools "run_query")
                                                                  (or has-notebook? has-sql-execution?))
                                   :has_dashboard_card_run   (contains? tools "run_dashboard_card")
                                   ;; The SQL guidance tells the model to write SQL and run it, so it needs the
                                   ;; SQL tools as well as everything run_query checks before it runs SQL.
                                   :has_sql_execution        has-sql-execution?
                                   ;; The document profile writes SQL with its own tools, not with the SQL tools above.
                                   :has_document_sql         (contains? tools "document_schema_collect")
                                   :custom_instructions      (not-empty
                                                              (case template-name
                                                                ;; both nlq templates (curated + general-search
                                                                ;; fallback) take the nlq custom instructions
                                                                ("natural-language-querying-only.selmer"
                                                                 "natural-language-querying-fallback.selmer")
                                                                (metabot.settings/metabot-nlq-system-prompt)
                                                                "sql-querying-only.selmer"
                                                                (metabot.settings/metabot-sql-system-prompt)
                                                                ;; default: internal.selmer and any other templates
                                                                (metabot.settings/metabot-chat-system-prompt)))}]
         (merge context template-context)))}))

(defn- apply-application-name-to-skills
  "`variables` with the skill texts naming the product by their `:application_name`, as the templates do."
  [{:keys [application_name] :as variables}]
  (let [rename #(metabot.u/apply-application-name % application_name)]
    (-> variables
        (m/update-existing :skill_always_on #(mapv rename %))
        (m/update-existing :skill_catalog #(some->> % (mapv (fn [skill] (update skill :description rename))))))))

(defn render-system-prompt-inputs
  "Render the system message string from the `inputs` that [[system-prompt-inputs]] returns."
  [{:keys [template-name template variables]}]
  (if template
    (render-system-prompt template (apply-application-name-to-skills variables))
    ;; Fallback if template not found
    (do
      (log/error "System prompt template not found:" template-name)
      (str "You are " (:metabot_name variables) ", a data analysis assistant for " (:application_name variables) "."))))

(defn build-system-message-content
  "Build complete system message content from profile and context. The parameters are those of
  [[system-prompt-inputs]].

  Tool-specific instructions are no longer embedded in the prompt; instead a
  skills manifest (one line per available skill) is rendered, and bodies are
  loaded on demand via the `load_skill` tool. SQL dialect instructions are
  preloaded into the message stream (see `metabase.metabot.skills`), not here.

  Per-request user context (current time, user info, viewing context, recent
  views) is not rendered here. It goes before the last user message, through
  [[metabase.metabot.agent.messages/render-context-block]]. This keeps the system prompt cacheable.

  Returns rendered system message string."
  [profile context tools capabilities]
  (render-system-prompt-inputs (system-prompt-inputs profile context tools capabilities)))

(defn context-injection
  "The formatted context block that goes before the user's message, or nil when `context` has nothing to show."
  [context]
  ;; Render only when one of these keys holds a non-empty string, so that the block never holds empty XML tags.
  (when (some #(string? (not-empty (get context %)))
              [:viewing_context :current_time :current_user_info :recent_views])
    (selmer/render (get-cached-message-injection-template)
                   context)))

(comment
  ;; Development examples

  ;; Load and render a template
  (def template (load-system-prompt-template "internal.selmer"))
  (render-system-prompt template {:metabot_name "Metabot"})

  ;; Clear cache during development
  (clear-cache!))
