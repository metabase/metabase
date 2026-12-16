(ns metabase-enterprise.serialization.v2.schema
  "Schemas of what the serialization API returns."
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::lint-rule-id
  "The rule an entity file breaks."
  [:enum :read-error :schema-error :missing-entity :circular-dependency :missing-database :missing-table :missing-field])

(mr/def ::lint-result
  "An error or warning of the entity file at the path `file`, relative to the export root."
  [:map {:closed true}
   [:rule_id ::lint-rule-id]
   [:file    :string]
   [:message :string]
   [:detail  [:maybe :string]]])

(mr/def ::lint-report
  "The lint report of entity files, in the shape of the report of `/api/ee/lint`."
  [:map {:closed true}
   [:status  [:enum :passed :failed]]
   [:summary [:map {:closed true}
              [:errors   nat-int?]
              [:warnings nat-int?]
              [:files    nat-int?]]]
   [:rules   [:map-of ::lint-rule-id [:map {:closed true}
                                      [:severity    [:enum :error :warning]]
                                      [:description :string]]]]
   [:results [:sequential ::lint-result]]])

(mr/def ::normalized-file
  "The entity file at `path`, relative to the export root, with its `content` as an export writes it."
  [:map {:closed true}
   [:path    :string]
   [:content :string]])

(mr/def ::normalize-report
  "The `::lint-report` of entity files, with the `files` an export writes for them."
  [:merge
   ::lint-report
   [:map {:closed true}
    [:files [:sequential ::normalized-file]]]])
