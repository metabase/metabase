(ns metabase.metabot.agent.streaming
  "Streaming helpers for the agent loop.
  Provides utilities for creating AI-SDK data parts and transducers for stream
  processing."
  (:require
   [buddy.core.codecs :as codecs]
   [metabase.metabot.agent.markdown-link-buffer :as markdown-link-buffer]
   [metabase.util.json :as json]))

(set! *warn-on-reflection* true)

;;; AI-SDK Data Types
;;
;; These match the Python AI Service's AISDKDataTypes enum

(def state-type "AI-SDK data type for state updates." "state")
(def code-edit-type "AI-SDK data type for code edits." "code_edit")
(def generated-entity-type "AI-SDK data type for generated entities." "generated_entity")
(def entity-saved-type "AI-SDK data type for saved-entity annotations." "entity_saved")
(def dashboard-saved-type "AI-SDK data type for a dashboard that a tool saved." "dashboard_saved")
(def adhoc-viz-type "AI-SDK data type for ad-hoc visualizations." "adhoc_viz")
(def static-viz-type "AI-SDK data type for static visualizations." "static_viz")
(def search-results-type "AI-SDK data type for a search tool's result list." "search_results")
(def tool-title-type "AI-SDK data type for a tool call's settled display title." "tool_title")
(def research-plan-update-type "AI-SDK data type for a Research plan edit's picker hydration." "research_plan_update")

(def ^:private ephemeral-data-types
  "Data types not written to MetabotMessage.data."
  ;; state is diffed separately into the row's state column
  ;; search_results and tool_title render under the client-only chain of
  ;; thought, never rehydrated
  #{search-results-type
    state-type
    tool-title-type})

(defn persistable-data-part?
  "True if `part` should be written to MetabotMessage.data.

  `state` parts are skipped because their value is diffed separately into MetabotMessage.state;
  duplicating the full blob in the message data would bloat storage. Non-data parts are always
  persistable here; each caller removes the stream metadata it does not store. Storage keeps
  `:start` as the `step-start` part that history replay splits steps at
  (see [[metabase.metabot.persistence/parts->storable-content]])."
  [part]
  (not (and (= :data (:type part))
            (contains? ephemeral-data-types (:data-type part)))))

;;; Query URL Encoding

(defn query->url-hash
  "Convert an MBQL 4 (legacy) or MBQL 5 query to a base64-encoded URL hash.
  When `display` is provided, includes it so the frontend renders the
  correct visualization type instead of defaulting to table.
  Used for /question# URLs."
  ([query]
   (query->url-hash query nil))
  ([query display]
   (-> (cond-> {:dataset_query query}
         display (assoc :display (name display)))
       json/encode
       (.getBytes "UTF-8")
       codecs/bytes->b64-str)))

(defn query->question-url
  "Convert a query to a /question# URL.
  Optional `display` sets the visualization type (e.g. :line, :bar)."
  ([query]
   (query->question-url query nil))
  ([query display]
   (str "/question#" (query->url-hash query display))))

;;; Data Part Constructors

(defn state-part
  "Create a STATE data part for streaming."
  [state-map]
  {:type :data
   :data-type state-type
   :data state-map})

(defn code-edit-part
  "Create a CODE_EDIT data part for streaming.
  Edit-data should be a map describing the code edit operation.

  This matches Python AI Service's:
  ai_sdk.create_data_part(data_type=AISDKDataTypes.CODE_EDIT, version=1, value=edit_data)"
  [edit-data]
  {:type :data
   :data-type code-edit-type
   :data edit-data})

(defn adhoc-viz-part
  "Create an ADHOC_VIZ data part for streaming.
  Value should be a map with :query (dataset query), :link (question URL),
  and optionally :title and :display.

  This matches Python AI Service's:
  ai_sdk.create_data_part(data_type=AISDKDataTypes.ADHOC_VIZ, version=1, value=adhoc_viz_value)"
  [value]
  {:type :data
   :data-type adhoc-viz-type
   :data value})

(defn static-viz-part
  "Create a STATIC_VIZ data part for streaming.
  Value should be a map with :entity_id (int) for the saved question or metric to render.

  This matches Python AI Service's:
  ai_sdk.create_data_part(data_type=AISDKDataTypes.STATIC_VIZ, version=1, value={\"entity_id\": entity_id})"
  [value]
  {:type :data
   :data-type static-viz-type
   :data value})

(defn generated-entity-part
  "Create a GENERATED_ENTITY data part for streaming. `entity` is a map describing
  a generated card (see the FE `GeneratedEntity` type): a titled visualization over
  a referenced query, with that query embedded so the FE can run and render it."
  [entity]
  {:type :data
   :data-type generated-entity-type
   :data entity})

(defn entity-saved-part
  "Create an ENTITY_SAVED data part for streaming. `value` is a map describing where a
  previously-generated inline chart was persisted: `{:chart_id <generated chart id>,
  :card_id <saved card id>, :destination {:type :id}}`. The FE resolves the card's
  and the destination's display names at render time."
  [value]
  {:type :data
   :data-type entity-saved-type
   :data value})

(defn dashboard-saved-part
  "Create a DASHBOARD_SAVED data part for streaming.
  The `value` describes a dashboard a tool created, edited, trashed or restored:
  `{:dashboard_id :action :name :url :collection_id :open :saved_charts}`.
  The frontend links it, reloads it when it is open, and opens it when `:open` is true."
  [value]
  {:type :data
   :data-type dashboard-saved-type
   :data value})

(defn search-results-part
  "Data part carrying a search tool's hit list (`:total_count` + `:results`),
  rendered under the search step in the chain of thought."
  [value]
  {:type :data
   :data-type search-results-type
   :data value})

(defn research-plan-update-part
  "Data part carrying the picker hydration for a Research plan edit — the metrics and
  dimension groups the FE needs to turn the agent's chosen groups into picker blocks.
  It rides here rather than in the tool's `:output` because the LLM only needs to know
  the edit happened, while the payload is large and grows with the metrics a group
  pulls in."
  [value]
  {:type :data
   :data-type research-plan-update-type
   :data value})

(defn tool-title-part
  "Data part carrying a tool call's display title, derived from what the tool
  actually read/did; [[expand-data-parts-xf]] stamps on the tool-call id it
  labels."
  [title]
  {:type :data
   :data-type tool-title-type
   :data {:title title}})

(defn viz-part
  "Return a `generated_entity` card data part for the frontend.

  The frontend runs and renders `query` in the conversation.
  The caller must supply a distinct `entity-id` (card ID) and
  `query-id`, plus a `title`; `display` and `description` are included when present, and so is
  `column-settings`, the `:column_settings` the frontend draws the chart with, under `:visualization_settings`."
  [{:keys [entity-id query-id query display title description column-settings]}]
  (generated-entity-part
   (cond-> {:type  "card"
            :id    entity-id
            :title title
            :query {:id query-id :query query}}
     display               (assoc :display (some-> display name))
     description           (assoc :description description)
     (seq column-settings) (assoc :visualization_settings {:column_settings column-settings}))))

(defn dashboard-entity-part
  "Return a `generated_entity` dashboard data part. `url` is the navigation path the
  FE will route to (e.g. `/auto/dashboard/table/123`), `title` is a short human label
  for the inline link card, and `id` is an optional entity id."
  [{:keys [id title url]}]
  (generated-entity-part
   (cond-> {:type "dashboard" :url url :title title}
     id (assoc :id id))))

;;; Stream Processing Transducers

(def expand-data-parts-xf
  "Stateless transducer that appends a tool-output's :data-parts after it, passing
  everything else through. Every object-shaped payload is stamped with its originating
  tool-call id, so the client can render it under the matching chain-of-thought step
  and the source stays traceable when debugging. Array payloads (e.g. todo_list) carry
  no keyed slot, so they're left as-is."
  (mapcat (fn [part]
            (if (= (:type part) :tool-output)
              (cons part (for [dp (get-in part [:result :data-parts])]
                           (cond-> dp
                             (map? (:data dp)) (assoc-in [:data :tool_call_id] (:id part)))))
              [part]))))

(defn combine-text-parts-xf
  "Transducer that merges each run of consecutive `:text` parts with the same `:id` into one `:text` part.

  The parts of one run are the deltas of one text block. Two text blocks stay two parts, as the stream to the client
  keeps them (see [[metabase.metabot.self.core/parts->aisdk-sse-xf]]). Parts with no `:id` also merge. Other parts
  pass through unchanged. A `nil` part is dropped."
  []
  (fn [rf]
    (let [pending (volatile! nil)]
      (fn
        ([] (rf))
        ([result]
         (let [p @pending]
           (vreset! pending nil)
           (rf (if p (unreduced (rf result p)) result))))
        ([result part]
         (let [prev @pending]
           (cond
             (nil? part)
             result

             (and prev
                  (= :text (:type prev) (:type part))
                  (= (:id prev) (:id part)))
             (do (vswap! pending update :text str (:text part))
                 result)

             :else
             (let [ret (if prev (rf result prev) result)]
               ;; after a reduced result no part goes downstream, so none waits for the completion
               (vreset! pending (when-not (reduced? ret) part))
               ret))))))))

(defn post-process-xf
  "Composed transducer for post-processing agent output.

  Applies in order:
  1. expand-data-parts-xf - Extract data-parts from tool outputs
  2. resolve-links-xf - Resolve metabase:// links in text parts

  Parameters:
  - initial-queries: Initial map of query-id to query data
  - initial-charts: Initial map of chart-id to chart data
  - link-registry-atom: Atom of {resolved-url original-metabase-uri}"
  [initial-queries initial-charts link-registry-atom]
  (comp
   expand-data-parts-xf
   (markdown-link-buffer/resolve-xf initial-queries initial-charts link-registry-atom)))
