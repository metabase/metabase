(ns metabase-enterprise.serialization.v2.schema
  "Schemas of what the serialization API returns."
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::lint-rule-id
  "The rule an entity file breaks: the name of the `:metabase.serialization.schema/error-type` of its error, or for a
  missing Database, Table or Field, the kind of it."
  [:enum :read-error :schema-error :missing-entity :missing-database :missing-table :missing-field])

(mr/def ::lint-result
  "An error or warning of one entity file, at its `/`-separated `file` path relative to the export root."
  [:map {:closed true}
   [:rule_id ::lint-rule-id]
   [:file    :string]
   [:message :string]
   [:detail  [:maybe :string]]])

(mr/def ::lint-report
  "The report of a lint of entity files, in the shape of the report of `/api/ee/lint`."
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
