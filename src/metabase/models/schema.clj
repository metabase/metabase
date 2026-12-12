(ns metabase.models.schema
  "Malli schemas shared by the serialized forms of models."
  (:require
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(defn- normalize-external-meta
  "The `:serdes/meta` of a serialized entity, `[{:model :schema_version}]`, from that meta or from the full path of an
  older export: its containers, outermost first, then the entity itself, each with its id."
  [path]
  (cond-> path
    (sequential? path) (-> peek (select-keys [:model :schema_version]) vector)))

(mr/def ::external-meta
  "The `:serdes/meta` of a serialized entity, which names its model and, when the model's spec declares one, its
  schema version."
  [:tuple {:decode/normalize normalize-external-meta}
   [:map {:closed true}
    [:model :string]
    [:schema_version {:optional true} pos-int?]]])

(mr/def ::external-date
  "A timestamp as serialization exports it, or as ingestion parses it back from an `_at` key."
  [:or :string ms/TemporalInstant])
