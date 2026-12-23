(ns metabase-enterprise.sandbox.schema
  (:require
   [metabase.lib-be.schema :as lib-be.schema]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.parameter :as lib.schema.parameter]
   [metabase.models.interface :as mi]
   [metabase.queries.schema :as queries.schema]
   [metabase.util :as u]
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

(def upgrade-failure-reasons
  "Why the upgrade could not copy a sandbox's card: a reason of the copy, a column type that no longer matches the
  Table, a card on another Database than the Table's, or an unexpected error."
  [:missing-question :circular-reference :missing-snippet :circular-snippet :malformed-template
   :snippet-changes-template :undefined-card-tag :invalid-segment-or-measure :column-types-mismatch :other-database
   :unexpected-error])

(mr/def ::upgrade-failure
  "The `:upgrade_failure` column of a failed Sandbox, decoded."
  [:map {:closed true}
   [:reason             (into [:enum {:decode/normalize keyword}] upgrade-failure-reasons)]
   [:message            :string]
   [:source_question_id ::lib.schema.id/card]
   [:card_id            {:optional true} ::lib.schema.id/card]
   [:card_ids           {:optional true} [:sequential ::lib.schema.id/card]]
   [:tag_name           {:optional true} :string]
   [:snippet_id         {:optional true} ::lib.schema.id/snippet]])

(def upgrade-failure-transform
  "Toucan transform spec for the Sandbox `upgrade_failure` column."
  {:in  mi/json-in
   :out (comp #(some->> % (lib/normalize ::upgrade-failure)) mi/json-out-with-keywordization)})

(def ^:private properties
  "The schema of each property of a Sandbox."
  {:id                   ::lib.schema.id/sandbox
   :group_id             ms/PositiveInt
   :table_id             ::lib.schema.id/table
   :card_id              ::lib.schema.id/card
   :attribute_remappings ::sandbox.attribute-remappings
   :upgrade_failure      ::upgrade-failure
   :table                :metabase.warehouse-schema.schema/table})

(mr/def ::sandbox
  "A Sandbox as selected from the app DB: every column of `:sandboxes`, plus `:table` some callers hydrate onto it."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:group_id :table_id :card_id :attribute_remappings :upgrade_failure :table]}))

(mr/def ::sandbox.update
  "What an update of a Sandbox takes: its `:id` and the columns to set."
  (mu/map-of
   properties
   {:required [:id]
    :optional [:group_id :table_id :card_id :attribute_remappings :upgrade_failure]}))

(mr/def ::sandbox.create
  "What creating a Sandbox takes: the columns of an update without the `:id`, and its group and Table."
  (mu/map-of
   properties
   {:required [:group_id :table_id]
    :optional [:card_id :attribute_remappings :upgrade_failure]}))

(mr/def ::upgrade-failure.response
  "Why a Sandbox failed its upgrade, as the API serves it."
  (let [base      [[:message         :string]
                   [:source_question [:maybe [:map {:closed true}
                                              [:id   ::lib.schema.id/card]
                                              [:name :string]]]]]
        shape     (fn [reason & ks]
                    [reason (into [:map {:closed true} [:reason [:= reason]]] (concat base ks))])
        tag-name  [:tag_name :string]
        named     #{:missing-question :circular-reference :missing-snippet :circular-snippet :undefined-card-tag}]
    (into [:multi {:dispatch (comp keyword :reason)}
           (shape :missing-question [:card_id ::lib.schema.id/card])
           (shape :circular-reference [:card_ids [:sequential ::lib.schema.id/card]])
           (shape :missing-snippet tag-name [:snippet_id {:optional true} ::lib.schema.id/snippet])
           (shape :circular-snippet tag-name [:snippet_id ::lib.schema.id/snippet])
           (shape :undefined-card-tag tag-name)]
          (map shape)
          (remove named upgrade-failure-reasons))))

(mr/def ::write-query
  "The query of a top sandbox question as a sandbox write gives it, or nil for an attribute-only sandbox."
  [:multi {:dispatch nil?}
   [true  :nil]
   [false ::lib-be.schema/maybe-legacy-query]])

(mr/def ::question
  "A sandbox question as the API serves it. `:state` and `:reread_error` are on the questions of a single-sandbox read."
  [:map {:closed true}
   [:id                 ::lib.schema.id/card]
   [:name               :string]
   [:type               ::queries.schema/card.type]
   [:source_question_id [:maybe ::lib.schema.id/card]]
   [:copied_at          ms/TemporalInstant]
   [:query              [:maybe [:map [:database ::lib.schema.id/database]]]]
   [:question_ids       [:sequential ::lib.schema.id/card]]
   [:state              {:optional true} [:maybe [:enum "current" "changed" "archived" "deleted"]]]
   [:reread_error       {:optional true} [:map {:closed true}
                                          [:error_code :string]
                                          [:message    :string]]]])

(mr/def ::copy.response
  "What the copy action returns."
  [:map {:closed true}
   [:questions [:sequential ::question]]
   [:copy_ids  [:map-of ::lib.schema.id/card ::lib.schema.id/card]]])

(mr/def ::reread.response
  "What a re-read of snapshots returns."
  [:map {:closed true}
   [:questions    [:sequential ::question]]
   [:query        [:map [:database ::lib.schema.id/database]]]
   [:replacements [:map-of ::lib.schema.id/card ::lib.schema.id/card]]
   [:added        [:sequential ::lib.schema.id/card]]
   [:dropped      [:sequential ::lib.schema.id/card]]])

(mr/def ::translate.response
  "What the translation of a draft query returns; `:cards` only for a translation to original ids."
  [:map {:closed true}
   [:query [:map [:database ::lib.schema.id/database]]]
   [:cards {:optional true} [:sequential [:map {:closed true}
                                          [:id              ::lib.schema.id/card]
                                          [:name            :string]
                                          [:type            ::queries.schema/card.type]
                                          [:display         ::lib.schema.common/keyword]
                                          [:database_id     ::lib.schema.id/database]
                                          [:table_id        [:maybe ::lib.schema.id/table]]
                                          [:result_metadata [:maybe ::queries.schema/card.result-metadata]]
                                          [:dataset_query   [:maybe [:map [:database ::lib.schema.id/database]]]]]]]])

(mr/def ::sandbox.write
  "What a sandbox write takes, through the sandbox endpoints and the permissions graph: an existing Sandbox's `:id`, or
  the group and Table of a new one; the attribute remappings; and `:query`, the query of its top sandbox question.
  A write without `:query` leaves the sandbox questions as they are, and a nil `:query` makes the Sandbox
  attribute-only. `:source_question_id`, with a `:query`, records the saved question the query was copied from. A
  `:card_id` that is not nil is refused."
  [:map {:closed true}
   [:id                   {:optional true} ::lib.schema.id/sandbox]
   [:group_id             {:optional true} ms/PositiveInt]
   [:table_id             {:optional true} ::lib.schema.id/table]
   [:card_id              {:optional true} [:maybe ::lib.schema.id/card]]
   [:attribute_remappings {:optional true} [:maybe ::sandbox.attribute-remappings]]
   [:query                {:optional true} [:maybe ::lib.schema/query]]
   [:source_question_id   {:optional true} [:maybe ::lib.schema.id/card]]])
