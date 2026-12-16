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
