(ns metabase.osi.schema
  "Malli schemas for the osi module."
  (:require
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.search.entity-retrieval.core :as entity-retrieval]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def ^:private max-item-len
  "Cap on each synonym/example string — these are short phrases or questions, not prose. They become
  embedded index docs, so this also keeps a single value under the embedding provider's token limit."
  1000)

(def ^:private max-list-len
  "Cap on the synonyms/examples list length — a curated entity needs a handful, not hundreds."
  50)

(defn normalize-ai-context
  "The OSI `ai_context` oneOf in the object form stored: the string shorthand becomes its `:instructions`."
  [ai-context]
  (if (string? ai-context) {:instructions ai-context} ai-context))

(mr/def ::osi-ai-context.ai-context
  "The `:ai_context` column of a OsiAiContext, decoded."
  [:map {:closed true :decode/normalize normalize-ai-context}
   [:instructions {:optional true} [:maybe [:string {:max entity-retrieval/max-instructions-len}]]]
   [:synonyms     {:optional true} [:sequential {:max max-list-len} [:string {:max max-item-len}]]]
   [:examples     {:optional true} [:sequential {:max max-list-len} [:string {:max max-item-len}]]]])

(mr/def ::osi-ai-context.entity-type
  [:enum {:decode/normalize (comp entity-retrieval/normalize-entity-type lib.schema.common/normalize-string-key)}
   "card" "table" "measure" "segment"])

(def ^:private properties
  "The schema of each property of an OsiAiContext, with the keys that hydration and serialization add."
  {:entity_type     ::osi-ai-context.entity-type
   :entity_local_id ms/PositiveInt
   :entity_id       ms/NanoIdString
   :ai_context      ::osi-ai-context.ai-context
   :created_at      ms/TemporalInstant
   :updated_at      ms/TemporalInstant
   :id              pos-int?
   :serdes/meta     ::models.schema/external-meta})

(mr/def ::osi-ai-context
  "A OsiAiContext as selected from the app DB: every column of `:osi_ai_context`."
  (mu/map-of
   properties
   {:optional         [:entity_local_id :entity_id :ai_context :created_at :updated_at]
    :optional-not-nil [:entity_type :id]}))

(mr/def ::osi-ai-context.update
  "What an update (or insert) of a OsiAiContext accepts: every column of `:osi_ai_context` except `id`, all optional."
  (mu/map-of
   properties
   {:optional         [:entity_local_id :entity_id :ai_context :created_at :updated_at]
    :optional-not-nil [:entity_type]}))

(mr/def ::osi-ai-context.create
  "What creating an OsiAiContext takes: its entity and its `ai_context`, and for an import its entity id."
  (mu/map-of
   properties
   {:required [:entity_type :entity_local_id]
    :optional [:entity_id :ai_context]}))

(mr/def ::osi-ai-context.update-by-id
  "What an update of an OsiAiContext by its `:id` takes: the id and the columns to change, each optional."
  [:merge
   ::osi-ai-context.update
   [:map {:closed true}
    [:id ms/PositiveInt]]])

(mr/def ::external-osi-ai-context
  "An OsiAiContext as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc properties
           :entity_local_id [:or :string ::lib.schema.id/table]
           :entity_id       ::models.schema/external-child-entity-id)
    {:required [:entity_type :entity_local_id :ai_context :entity_id]
     :optional [:serdes/meta]})])
