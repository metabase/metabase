(ns metabase.metabot.tools.metadata
  "Metadata tool wrappers."
  (:require
   [medley.core :as m]
   [metabase.metabot.curation :as curation]
   [metabase.metabot.scope :as scope]
   [metabase.metabot.tools.core :as tools]
   [metabase.metabot.tools.entity-details :as entity-details-tools]
   [metabase.metabot.tools.field-stats :as field-stats-tools]
   [metabase.metabot.tools.recoverable.common :as recoverable.common]
   [metabase.metabot.tools.resources :as resources-tools]
   [metabase.metabot.tools.shared :as shared]
   [metabase.metabot.tools.shared.instructions :as instructions]
   [metabase.metabot.tools.shared.llm-shape :as llm-shape]
   [metabase.metabot.tools.util :as tools.u]
   [metabase.util.log :as log]))

(set! *warn-on-reflection* true)

(def ^:private max-input-ids 5)

(tools/defrecoverable too-many-ids!
  "The call contains too many IDs for one data source type."
  {:payload [:map {:closed true}
             [:label [:enum "table" "model" "metric"]]
             [:count :int]]}
  [{:keys [label count]}]
  {:message (str "Too many " label " IDs provided (" count "). Limit each source type to "
                 max-input-ids " IDs per call.")
   :recovery [{:text "Split the IDs across multiple calls." :uses #{}}]})

(defn- validate-id-count
  [ids label]
  (when (> (count ids) max-input-ids)
    (too-many-ids! {:label label :count (count ids)})))

(def ^:private list-available-fields-schema
  [:map {:closed true}
   [:table_ids [:sequential :int]]
   [:model_ids [:sequential :int]]
   [:metric_ids [:sequential :int]]])

(defn- source-entity-type
  "Check that the current user can read `entity-id` as a Metabot resource, and return the entity type to read
  it as: `:table` for a table, or the card's own type for a card, whichever card type was requested."
  [requested-type entity-id]
  (if (= requested-type :table)
    (do (resources-tools/check-table-resource-database entity-id)
        ;; an inactive table is missing, as the details treat it, not uncurated
        (tools.u/get-table entity-id :db_id)
        :table)
    ;; Users call saved questions metrics, and `list_available_fields` has no argument for questions. A card in the
    ;; wrong list is read at its own type, and the output groups it under that type.
    (:type (resources-tools/check-card-resource-database entity-id))))

(defn- check-curated!
  "Under curated-only, throw unless the source is within curated content. `entity-type` is the type
  that `source-entity-type` returned."
  [entity-type entity-id]
  (when (shared/curated-only?)
    (curation/check-curated-subject! (str (name entity-type) " " entity-id)
                                     (case entity-type
                                       :table    ["table" entity-id]
                                       :metric   ["metric" entity-id]
                                       (:model :question) ["card" entity-id]))))

(defn- source-metadata
  [{:keys [entity-type entity-id]}]
  (let [entity-type (source-entity-type entity-type entity-id)]
    (check-curated! entity-type entity-id)
    (cond-> (if (= entity-type :metric)
              (entity-details-tools/get-metric-details
               {:metric-id entity-id
                :with-default-temporal-breakout? false
                :with-field-values? false
                :with-queryable-dimensions? false
                :with-segments? true})
              (entity-details-tools/get-table-details
               {:entity-type entity-type
                :entity-id entity-id
                :with-fields? true
                :with-field-values? false
                :with-related-tables? false
                :with-metrics? false
                :with-default-temporal-breakout? false
                :with-measures? true
                :with-segments? true}))
      ;; under curated-only a card's details omit its definition, as read_resource's do
      (shared/curated-only?) (update :structured-output dissoc :query_json))))

(defn- metadata-fault-entry
  [{:keys [entity-type entity-id] :as item} e]
  (log/error e "Failed to fetch metadata" item)
  {:item item :failed? true
   :output (str "Could not load metadata for " (name entity-type) " " entity-id
                ". Continue with another data source.")})

(defrecord MetadataSourceTool []
  tools/Tool
  (declaration [_]
    {:name "list_available_fields"
     :description "Retrieve metadata for a table, model, or metric."
     :scope scope/agent-metadata-read
     :args [:map {:closed true}
            [:entity-type [:enum :table :model :metric]]
            [:entity-id :int]]})
  (handle [_ {:keys [entity-type entity-id] :as item} _ctx]
    (tools/with-entity {:kind entity-type :id entity-id}
      (let [result (source-metadata item)]
        (if-let [structured (:structured-output result)]
          {:output "" :structured-output structured}
          (if (contains? tools/refusal-status-codes (:status-code result))
            (recoverable.common/not-found! {:kind entity-type :id entity-id})
            (throw (ex-info "No metadata returned for data source" item)))))))
  tools/BatchedTool
  (batched-declaration [_ declaration]
    (assoc declaration
           :description (str "Retrieve metadata for up to 5 tables, 5 models, and 5 metrics per call. "
                             "A saved question ID can go in `model_ids` or `metric_ids`.")
           :args list-available-fields-schema))
  (batched-args [_ {table-ids :table_ids model-ids :model_ids metric-ids :metric_ids}]
    (into []
          (mapcat (fn [[kind ids]]
                    (validate-id-count ids (name kind))
                    (map (fn [id] {:entity-type kind :entity-id id}) ids)))
          [[:table table-ids] [:model model-ids] [:metric metric-ids]]))
  (compose [_ entries _ctx]
    (let [metadata (reduce (fn [metadata {:keys [failed? output structured-output]}]
                             (if failed?
                               (update metadata :errors conj output)
                               (update metadata (case (:type structured-output)
                                                  :table :tables
                                                  :model :models
                                                  :metric :metrics
                                                  :question :questions)
                                       conj structured-output)))
                           {:result-type :metadata :tables [] :models [] :metrics [] :questions [] :errors []}
                           entries)]
      {:output (llm-shape/get-metadata-result->xml metadata)
       :structured-output metadata})))

(def ^:private metadata-source-tool (->MetadataSourceTool))

(defn- format-field-metadata-output
  ;; NOTE: keep in sync with the :field-metadata branch of metabase.metabot.tools.resources/format-content
  [{:keys [field_id value_metadata portable_fk reference reference_name source_table table_reference]}]
  (llm-shape/field-metadata->xml {:field_id field_id :value_metadata value_metadata
                                  :portable_fk portable_fk :reference reference :reference_name reference_name
                                  :source_table source_table :table_reference table_reference}))

(defn- add-output
  "Add :output to a tool result that has :structured-output, using the given format-fn."
  [result format-fn]
  (m/assoc-some result :output (some-> result :structured-output format-fn)))

(defrecord ListAvailableFieldsTool []
  tools/Tool
  (declaration [_]
    (tools/batched-declaration metadata-source-tool (tools/declaration metadata-source-tool)))
  (handle [_ args ctx]
    (tools/with-batched-entries metadata-source-tool args ctx {:on-item-fault metadata-fault-entry}
      (fn [entries]
        (let [result (tools/compose metadata-source-tool entries ctx)]
          (when (and (seq entries) (every? :failed? entries))
            (tools/all-items-failed! {:count (count entries) :output (:output result)}))
          result)))))

(def list-available-fields-tool
  "The `list_available_fields` tool."
  (->ListAvailableFieldsTool))

(def ^:private get-field-values-schema
  [:map {:closed true}
   [:data_source [:enum "table" "model" "metric" "question" "report"]]
   [:source_id :int]
   [:field_id [:or :string :int]]])

(tools/defrecoverable already-read-values!
  "A field whose earlier `get_field_values` calls in this turn returned this same output."
  {:payload [:map {:closed true}
             [:field-id [:or :string :int]]
             [:kind     :keyword]
             [:id       :int]]}
  [{:keys [field-id kind id]}]
  {:message  (str "You already read the values of field " field-id " of " (name kind) " " id
                  " in this turn, and they have not changed.")
   :recovery [{:uses #{}
               :text (str "Use the user's value in the spelling of the list that the call returned. The list is a"
                          " sample: if it does not have the value, use the value in the same format, never another listed"
                          " value. Then build the query or the answer now.")}]})

(defrecord GetFieldValuesTool []
  tools/Tool
  (declaration [_]
    {:name "get_field_values"
     :description (str "Return metadata for a given field of a given data source.\n\n"
                       instructions/field-values-sample-rule)
     :scope scope/agent-metadata-read
     :args get-field-values-schema})
  (handle [_ {data-source :data_source source-id :source_id field-id :field_id} {:keys [memory-atom]}]
    (let [kind        (if (= data-source "report") :question (keyword data-source))
          ;; Ids start at 1. The lookups below check their id with a schema, so a guessed id 0 would fail there
          ;; as an internal error that ends the turn. Report it as the not-found error of any other missing id.
          _           (when (< source-id 1)
                        (recoverable.common/not-found! {:kind kind :id source-id}))
          entity-type (tools/with-entity {:kind kind :id source-id}
                        (source-entity-type kind source-id))]
      (check-curated! entity-type source-id)
      (tools/with-entity {:kind :field :id field-id}
        (let [result (add-output (field-stats-tools/field-values {:entity-type (name entity-type)
                                                                  :entity-id source-id
                                                                  :field-id field-id
                                                                  :limit nil})
                                 format-field-metadata-output)]
          ;; Models can repeat this call until they run out of steps, mostly when the word in the request is not in
          ;; the list of values. A field id can come as a number or as a string.
          (when (resources-tools/repeated-read? memory-atom
                                                [::field-values entity-type source-id (str field-id)]
                                                (:output result))
            (already-read-values! {:field-id field-id :kind entity-type :id source-id}))
          result)))))

(def get-field-values-tool
  "The `get_field_values` tool."
  (->GetFieldValuesTool))
