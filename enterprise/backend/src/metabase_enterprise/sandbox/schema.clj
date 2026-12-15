(ns metabase-enterprise.sandbox.schema
  (:require
   [malli.util :as mut]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.interface :as mi]
   [metabase.models.schema :as models.schema]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.schema]))

(mr/def ::attribute-remappings
  "value must be a valid attribute remappings map (attribute name -> remapped name)"
  [:maybe
   [:map-of
    [:schema
     {:decode/normalize (fn [x]
                          (cond-> x
                            (keyword? x) u/qualified-name))}
     ms/NonBlankString]
    [:orn
     [:field-name       ms/NonBlankString]
     [:field-id         ::lib.schema.id/field]
     [:parameter-target [:ref ::lib.schema.parameter/target]]]]])

(defn normalize-attribute-remappings
  "Normalize the Sandbox `attribute_remappings` map."
  [attribute-remappings]
  (lib/normalize ::attribute-remappings attribute-remappings))

(def attribute-remappings-transform
  "Toucan transform spec for the Sandbox `attribute_remappings` column."
  {:in  (comp mi/json-in normalize-attribute-remappings)
   :out (comp normalize-attribute-remappings mi/json-out-without-keywordization)})

(mr/def ::sandbox.attribute-remappings
  "The `:attribute_remappings` column of a Sandbox, decoded."
  ::attribute-remappings)

(def ^:private properties
  "The schema of each property of a Sandbox."
  {:id                   ::lib.schema.id/sandbox
   :group_id             ms/PositiveInt
   :table_id             ::lib.schema.id/table
   :card_id              ::lib.schema.id/card
   :attribute_remappings ::sandbox.attribute-remappings
   :table                :metabase.warehouse-schema.schema/table})

(mr/def ::sandbox
  "A Sandbox as selected from the app DB: every column of `:sandboxes`, plus `:table` some callers hydrate onto it."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:group_id :table_id :card_id :attribute_remappings :table]}))

(mr/def ::sandbox.update
  "What an update of a Sandbox takes: its `:id` and the columns to set."
  (models.schema/map-of
   properties
   {:required [:id]
    :optional [:group_id :table_id :card_id :attribute_remappings]}))

(mr/def ::sandbox.create
  "What creating a Sandbox takes: the columns of an update without the `:id`, and its group and Table."
  (models.schema/map-of
   properties
   {:required [:group_id :table_id]
    :optional [:card_id :attribute_remappings]}))
