(ns metabase.serialization.schema
  "Schemas of serialization that other namespaces and modules can use."
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::error-type
  "The `:type` in the ex-data of each error of [[metabase.serialization.error]]:

  - `::read-error-type`: the file of an entity, or a file beside it, does not read.
  - `::schema-error-type`: an entity, or a query in it, does not match its schema.
  - `::load-error-type`: an entity fails to load, or the entities depend on each other in a cycle that no import breaks.
  - `::extract-error-type`: a row fails to export.
  - `::target-not-found-error-type`: a row that a reference or a database id names does not exist."
  [:enum
   ::read-error-type
   ::schema-error-type
   ::load-error-type
   ::extract-error-type
   ::target-not-found-error-type])

(mr/def ::lint-rule-id
  "The rule an entity file breaks: the name of the `::error-type` of its error."
  [:enum "read-error-type" "schema-error-type" "load-error-type"])

(mr/def ::lint-result
  "The error of one entity file, at its `/`-separated `file` path relative to the export root."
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

(mr/def ::normalized-file
  "A file an export writes at `path`, with its `content`, for the entity of the entity file at `source`."
  [:map {:closed true}
   [:source  :string]
   [:path    :string]
   [:content :string]])

(mr/def ::normalize-report
  "A `::lint-report` of entity files, with the `files` an export writes for their entities once an import loads them."
  [:merge
   ::lint-report
   [:map {:closed true}
    [:files [:sequential ::normalized-file]]]])
