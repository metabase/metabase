(ns metabase-enterprise.sandbox.schema
  (:require
   [malli.util :as mut]
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.interface :as mi]
   [metabase.queries.schema :as queries.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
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

(mr/def ::sandbox
  "A Sandbox as selected from the app DB: every column of `:sandboxes`, plus `:table` some callers hydrate onto it."
  [:map {:closed true}
   [:id                   ms/PositiveInt]
   [:group_id             {:optional true} [:maybe ms/PositiveInt]]
   [:table_id             {:optional true} [:maybe ::lib.schema.id/table]]
   [:card_id              {:optional true} [:maybe ::lib.schema.id/card]]
   [:attribute_remappings {:optional true} [:maybe ::sandbox.attribute-remappings]]
   [:dataset_query        {:optional true} [:maybe ::lib.schema/query]]
   [:result_metadata      {:optional true} [:maybe ::queries.schema/card.result-metadata]]
   [:content_hash         {:optional true} [:maybe :string]]
   [:conversion_state     {:optional true} [:maybe [:enum :closed :failed]]]
   [:query_updated_at     {:optional true} [:maybe ms/TemporalInstant]]
   [:table                {:optional true} [:maybe :metabase.warehouse-schema.schema/table]]])

(mr/def ::sandbox.update
  "What an update of a Sandbox takes: its `:id` and the columns to set."
  [:map {:closed true}
   [:id                   ::lib.schema.id/sandbox]
   [:group_id             {:optional true} [:maybe ms/PositiveInt]]
   [:table_id             {:optional true} [:maybe ::lib.schema.id/table]]
   [:card_id              {:optional true} [:maybe ::lib.schema.id/card]]
   [:attribute_remappings {:optional true} [:maybe ::sandbox.attribute-remappings]]
   [:dataset_query        {:optional true} [:maybe ::lib.schema/query]]
   [:result_metadata      {:optional true} [:maybe ::queries.schema/card.result-metadata]]
   [:content_hash         {:optional true} [:maybe :string]]
   [:conversion_state     {:optional true} [:maybe [:enum :closed :failed]]]
   [:query_updated_at     {:optional true} [:maybe ms/TemporalInstant]]])

(mr/def ::sandbox.create
  "What creating a Sandbox takes: the columns of an update without the `:id`, and its group and Table."
  [:merge
   (mut/dissoc ::sandbox.update :id)
   [:map {:closed true}
    [:table_id ::lib.schema.id/table]
    [:group_id ms/PositiveInt]]])

(mr/def ::sandbox.write
  "The body of a sandbox write."
  [:map {:closed true}
   [:id                   {:optional true} ms/PositiveInt]
   [:table_id             {:optional true} ms/PositiveInt]
   [:group_id             {:optional true} ms/PositiveInt]
   [:card_id              {:optional true}
    (mu/refuse #(tru "A sandbox no longer takes card_id. Use source_question_id or dataset_query."))]
   [:dataset_query        {:optional true} [:or :nil ::lib-be.schema/maybe-legacy-query]]
   [:source_question_id   {:optional true} ms/PositiveInt]
   [:attribute_remappings {:optional true} ::attribute-remappings]])

(mr/def ::failed-sandbox
  "A sandbox that failed conversion, with the names and location an admin needs to find it."
  [:map
   [:id          ::lib.schema.id/sandbox]
   [:group_id    ms/PositiveInt]
   [:group_name  :string]
   [:table_id    ::lib.schema.id/table]
   [:table_name  :string]
   [:database_id ::lib.schema.id/database]
   [:schema      [:maybe :string]]])

(mr/def ::close-result
  "The result of closing a sandbox write without saving it."
  [:multi {:dispatch :status}
   [:closed  [:map [:status [:= :closed]] [:dataset_query :map]]]
   [:refused [:map [:status [:= :refused]] [:message :string]]]])

(mr/def ::conversion-failure
  "Why a failed-conversion sandbox has no sandbox query."
  (let [source-question [:source_question [:map
                                           [:id            ::lib.schema.id/card]
                                           [:name          :string]
                                           [:dataset_query :map]]]]
    [:multi {:dispatch :status}
     [:closes  [:map [:status [:= :closes]] source-question]]
     [:refused [:map [:status [:= :refused]] [:message :string] source-question]]
     [:deleted [:map [:status [:= :deleted]]]]]))
