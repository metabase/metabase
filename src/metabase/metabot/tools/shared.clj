(ns metabase.metabot.tools.shared
  "Shared tool helpers and state accessors."
  (:require
   [malli.util :as mut]
   [metabase.metabot.curation :as curation]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(def show-chart-arg
  "The `show_chart` argument of the tools that build a query. Passing false shows the user nothing, for a query the
   model builds only to read its values with run_query.

   The model is told about it only where run_query can read the results, and there it is required: see
   [[with-required-show-chart]]. A call is checked against this optional form, so a call that leaves it out is
   still accepted, and its query is shown."
  [:show_chart {:optional true
                :description (str "Pass true for a query the user should see: they asked to see the data, a list or "
                                  "a chart. Pass false for a query you build only to read its values with run_query: "
                                  "the user is then shown nothing, so give them the values in your answer.")}
   [:maybe :boolean]])

(defn- update-args-schema
  "Returns the tool definition `tool` with `f` applied to the arguments schema in its `:schema`, which is what the
   model is told."
  [tool f]
  (update tool :schema (fn [[arrow [cat args-schema] output]]
                         [arrow [cat (f args-schema)] output])))

(defn without-show-chart
  "Returns the tool definition `tool` with `show_chart` left out of its `:schema`, so the model is not told about the
   argument. A tool without the argument is returned unchanged."
  [tool]
  (update-args-schema tool #(mut/dissoc % :show_chart)))

(defn with-required-show-chart
  "Returns the tool definition `tool` with `show_chart` required and non-null in its `:schema`, so the model decides
   for each query it builds whether the user sees it. Only what the model is told changes: a call is still checked
   against the declaration's optional argument. A tool without the argument is returned unchanged."
  [tool]
  (update-args-schema tool (fn [args-schema]
                             (mut/transform-entries
                              args-schema
                              (partial mapv (fn [[k props _ :as entry]]
                                              (if (= k :show_chart)
                                                [k (dissoc props :optional) :boolean]
                                                entry)))))))

(def chart-types
  "Display types the chart tools can produce, as model-facing strings. The main
  and document chart tool enums derive from this list; the Slackbot query tool
  has its own smaller enum."
  ["table" "bar" "line" "pie" "sunburst" "treemap" "boxplot" "area" "combo"
   "row" "pivot" "scatter" "waterfall" "sankey" "scalar"
   "smartscalar" "gauge" "progress" "funnel" "object" "map"])

(def max-decimals
  "The most decimal places a column can be given. The frontend formats numbers with `Intl.NumberFormat`, whose
  `maximumFractionDigits` stops at 20."
  20)

(def columns-arg-schema
  "The `columns` of a chart's visualization settings, as the model gives them: a number format for each column it
  names. `metabase.metabot.tools.charts.settings` turns them into `:column_settings`."
  [:sequential {:min 1
                :description (str "Number formats for columns of the query's results. Give only the columns whose "
                                  "format the user asked about, or that hold a percentage. Leave out the rest: they "
                                  "keep their default format.")}
   [:map {:closed true}
    [:column {:optional true
              :description (str "The name of the column in the query's results, such as a SQL alias or the name "
                                "of an aggregation. It can be left out when the results have one numeric column.")}
     :string]
    [:format {:optional true
              :description (str "`percent` shows a fraction as a percentage: 0.423 as 42.3%. Use it only for a "
                                "column whose values are fractions, where 1 means 100%. Never use it for values "
                                "already on a 0-100 scale, which would show 42.3 as 4,230%. Left out, the column "
                                "keeps the format it has.")}
     [:enum "percent"]]
    [:decimals {:optional true
                :description "The number of decimal places to show. Left out, the column keeps its precision."}
     [:int {:min 0 :max max-decimals}]]]])

(def visualization-arg
  "The optional `visualization` argument of the tools that build a query: the chart type the query is drawn as, and
  the number formats of its columns."
  [:visualization {:optional true} [:map {:closed true}
                                    [:chart_type (into [:enum] chart-types)]
                                    [:columns {:optional true} columns-arg-schema]]])

(defn visualization-columns
  "The column formats a `visualization` argument gives, or nil. The tool args keep nested keys as the model sent them,
  so `columns` may be a string or keyword key."
  [visualization]
  (some-> visualization (update-keys (comp keyword name)) :columns not-empty))

(defn visualization-chart-type-or-nil
  "The chart type keyword a `visualization` argument names, or nil when it names none. The tool args keep nested keys
  as the model sent them, so `chart_type` may be a string or keyword key, in either case style."
  [visualization]
  (some-> visualization (update-keys (comp keyword u/->kebab-case-en name)) :chart-type keyword))

(defn visualization-chart-type
  "The chart type keyword a `visualization` argument names, or `:table` when it names none. See
  [[visualization-chart-type-or-nil]]."
  [visualization]
  (or (visualization-chart-type-or-nil visualization) :table))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *memory-atom*
  "Dynamic memory atom bound for tools that need access to agent state."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *metabot*
  "The resolved Metabot row for the current agent session. Bound during the agent loop
   so that tools can scope queries to the correct metabot instance's collection."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *profile-id*
  "The profile keyword for the current agent session, e.g. `:nlq`. Bound during the
   agent loop so that tools can adapt their output to the active profile."
  nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *tool-call-id*
  "The LLM provider's id of the tool call that is running, bound for the length of the call. Each call of a turn runs
  on its own thread, so agent memory, which the calls share, cannot hold it."
  nil)

(defn curated-only?
  "Whether the current session's tools may only reach curated content: its Metabot has `use_verified_content` on and
  its profile isn't exempt (see [[curation/curated-only?]]). False outside an agent session, where no Metabot is
  bound."
  []
  (curation/curated-only? *metabot* *profile-id*))

(defn current-memory
  "Returns the current agent memory map, or nil if not in an agent context."
  []
  (when *memory-atom*
    @*memory-atom*))

(defn current-conversation-id
  "The current conversation's id (a UUID string) from agent memory, or nil outside a
  conversation-backed run. Tools use it to record which conversation an entity they
  create came from (e.g. `save_entity` stamps it onto the saved card)."
  []
  (:conversation-id (current-memory)))

(defn current-message-id
  "The pk of the assistant MetabotMessage that the current turn writes, from agent memory, or nil when the turn has
  none."
  []
  (:message-id (current-memory)))

(defn query-run-link
  "What a query that the running tool call runs belongs to, as the query's `:info` records it: the conversation, the
  assistant message of the turn, and the tool call. Nil outside a conversation."
  []
  (when-let [conversation-id (current-conversation-id)]
    (let [message-id   (current-message-id)
          ;; The id is model output. The column holds 255 characters, as `metabot_tool_call.tool_call_id` does.
          tool-call-id (some-> *tool-call-id* str not-empty)]
      (cond-> {:metabot-conversation-id conversation-id}
        (pos-int? message-id) (assoc :metabot-message-id message-id)
        tool-call-id          (assoc :metabot-tool-call-id (cond-> tool-call-id
                                                             (> (count tool-call-id) 255) (subs 0 255)))))))

(defn request-canceled-chan
  "The channel that receives a value when the current turn's request is canceled, or nil when the turn has none."
  []
  (:request-canceled-chan (current-memory)))

(defn current-queries-state
  "Returns the current queries state map from agent memory.
  Reads the memory in `memory-atom`, which a tool gets in its ctx, or else the bound [[*memory-atom*]]."
  ([]
   (current-queries-state *memory-atom*))
  ([memory-atom]
   (get-in (some-> memory-atom deref) [:state :queries] {})))

(defn current-charts-state
  "Returns the current charts state map from agent memory."
  []
  (get-in (current-memory) [:state :charts] {}))

(defn current-client-ids
  "Ids of the queries and charts the client supplied, as opposed to ones the agent's tools wrote.
  They come from this request's viewing context, plus the ones earlier turns stored. A refusal to
  present one of these is a real access attempt and gets the audited treatment; see
  `metabase.metabot.tools.shared.content-store`."
  []
  (let [memory (current-memory)]
    (into (set (get-in memory [:state :client-ids])) (:client-ids memory))))

(defn current-chart-configs-state
  "Returns the current chart-configs state map from agent memory.
  Chart configs contain pre-materialized series data from the frontend viewing context."
  []
  (get-in (current-memory) [:state :chart-configs] {}))

(defn tool-offered?
  "Whether the current agent session recorded its tools and offers the one named `tool-name`.
  A session that did not record its tools does not count as offering it, so text that promises the model a tool is
  never shown on a guess."
  [tool-name]
  (contains? (:tool-names (current-memory)) tool-name))

(defn current-context
  "Returns the current agent context from memory."
  []
  (get (current-memory) :context))

(defn with-memory
  "Helper for debugging memory-bound tools when needed."
  [f]
  (if *memory-atom*
    (f)
    (do
      (log/warn "Tool called without bound memory atom")
      (f))))
