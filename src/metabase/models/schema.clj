(ns metabase.models.schema
  "What the Malli schemas of models share."
  (:require
   [metabase.api.common :as api]
   [metabase.config.core :as config]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(defn- normalize-external-meta
  "The `:serdes/meta` of a serialized entity, from the full path of an older export: its containers, outermost first,
  then the entity itself, each with its id."
  [path]
  (cond-> path
    (sequential? path) (-> peek (select-keys [:model]) vector)))

(mr/def ::external-meta
  "The `:serdes/meta` of a serialized entity, which names its model."
  [:tuple {:decode/normalize normalize-external-meta}
   [:map {:closed true}
    [:model :string]]])

(mr/def ::external-child-entity-id
  "The entity id of a serialized entity that nests in its parent, by default a new one, as an import gives it."
  [:schema {:default/fn u/generate-nano-id} ms/NanoIdString])

(mr/def ::external-date
  "A timestamp as serialization exports it, or as ingestion parses it back from an `_at` key."
  [:or :string ms/TemporalInstant])

(mr/def ::creator-id
  "The id of the User who created an entity. A serialized entity names them by email instead, as
  `::external-creator-id`, which the external registry of serialized entities puts in its place."
  ::lib.schema.id/user)

(defn- importing-user-email
  "The email of the User the current request acts for, or else of the internal User."
  []
  (or (:email @api/*current-user*) config/internal-mb-user-email))

(mr/def ::external-creator-id
  "The email of the User who created a serialized entity, by default the User who imports it, or the internal User
  when no User does."
  [:schema {:default/fn importing-user-email} ::lib.schema.id/external-user])
