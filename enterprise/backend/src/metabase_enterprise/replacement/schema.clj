(ns metabase-enterprise.replacement.schema
  (:require
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.source-swap.schema :as source-swap.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(mr/def ::source-entity-id
  [:or ::lib.schema.id/card ::lib.schema.id/table])

(mr/def ::source-entity-type
  [:enum :card :table :transform])

(mr/def ::source-ref
  [:tuple ::source-entity-type ::source-entity-id])

(mr/def ::run-id
  pos-int?)

(mr/def ::run-status
  [:enum :pending :started :succeeded :failed :canceled :timeout])

(mr/def ::run
  [:map
   [:id ::run-id]
   [:status ::run-status]
   [:is_active [:maybe :boolean]]
   [:source_entity_type ::source-entity-type]
   [:source_entity_id ::source-entity-id]
   [:target_entity_type ::source-entity-type]
   [:target_entity_id ::source-entity-id]
   [:progress [:maybe number?]]
   [:message [:maybe :string]]
   [:user_id [:maybe ::lib.schema.id/user]]
   [:start_time ms/TemporalInstant]
   [:end_time [:maybe ms/TemporalInstant]]])

(mr/def ::column
  [:map
   [:id             [:maybe ::lib.schema.id/field]]
   [:name           :string]
   [:display_name   :string]
   [:base_type      [:maybe :string]]
   [:effective_type [:maybe :string]]
   [:semantic_type  [:maybe :string]]])

(mr/def ::error-type
  [:enum :cycle-detected :database-mismatch :incompatible-implicit-joins :affects-gtap-policies])

(mr/def ::column-mapping
  [:map
   [:source {:optional true} [:maybe ::column]]
   [:target {:optional true} [:maybe ::column]]
   [:errors {:optional true} [:sequential ::source-swap.schema/column-error]]])

(mr/def ::check-replace-source-response
  [:map
   [:success         :boolean]
   [:errors          {:optional true} [:sequential ::error-type]]
   [:column_mappings {:optional true} [:sequential ::column-mapping]]])

(def ^:private properties
  "The schema of each property of a ReplacementRun."
  {:source_entity_type [:or :keyword :string]
   :source_entity_id   ms/PositiveInt
   :target_entity_type [:or :keyword :string]
   :target_entity_id   ms/PositiveInt
   :status             [:or :keyword :string]
   :is_active          :boolean
   :progress           number?
   :message            :string
   :user_id            ::lib.schema.id/user
   :start_time         ms/TemporalInstant
   :end_time           ms/TemporalInstant
   :id                 ms/PositiveInt})

(mr/def ::replacement-run
  "A ReplacementRun as selected from the app DB: every column of `:source_replacement_run`."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:source_entity_type :source_entity_id :target_entity_type :target_entity_id :status :is_active
               :progress :message :user_id :start_time :end_time]}))

(mr/def ::replacement-run.update
  "What an update (or insert) of a ReplacementRun accepts: every column of `:source_replacement_run` except `id`, all optional."
  (models.schema/map-of
   properties
   {:optional [:source_entity_type :source_entity_id :target_entity_type :target_entity_id :status :is_active
               :progress :message :user_id :start_time :end_time]}))
