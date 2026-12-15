(ns metabase.glossary.schema
  "Malli schemas for the glossary module."
  (:require
   [metabase.config.core :as config]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.schema :as models.schema]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mr/def ::glossary.term
  ms/NonBlankString)

(mr/def ::glossary.definition
  ms/NonBlankString)

(mr/def ::glossary.row
  "Every column of a Glossary, with its default if it has one. The schemas of a Glossary select theirs from it and
  say which they require."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:term       ::glossary.term]
   [:definition ::glossary.definition]
   [:creator_id [:maybe ::lib.schema.id/user]]
   [:entity_id  ms/NanoIdString]
   [:created_at [:maybe ms/TemporalInstant]]
   [:updated_at [:maybe ms/TemporalInstant]]])

(mr/def ::glossary
  "A Glossary as selected from the app DB: every column of `:glossary`."
  [:require-only ::glossary.row [:id]])

(mr/def ::glossary.update
  "A Glossary entry by its `id` with the columns to change, each optional."
  [:partial
   [:select-keys ::glossary.row
    [:id :term :definition :creator_id :entity_id :created_at :updated_at]]
   [:id]
   [:term :definition]])

(mr/def ::glossary.create
  "What creating a Glossary takes: the columns of an update without the `:id` and the columns the product sets, and its
  term, definition and creator, and for an import its entity id."
  [:partial
   [:select-keys ::glossary.row
    [:term :definition :creator_id :entity_id]]
   [:term :definition :creator_id]])

(mr/def ::external-glossary
  "A Glossary as serialization writes it, with portable references in place of ids."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:require-only
     [:select-keys ::glossary.row [:entity_id :term :definition :creator_id]]
     [:entity_id :term :definition]]
    [:map {:closed true}
     [:creator_id [:and {:default config/internal-mb-user-email} ::lib.schema.id/user]]
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])
