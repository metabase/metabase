(ns metabase.serialization.schema
  "Schemas of serialization that other namespaces and modules can use."
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::error-type
  "The `:type` in the ex-data of each error of [[metabase.serialization.error]]:

  - `::target-not-found-error-type`: a row that a reference or a database id names does not exist.
  - `::unreadable-entity-error-type`: the file of an entity cannot be read as an entity.
  - `::invalid-entity-error-type`: an entity does not match the schema of its model.
  - `::invalid-query-error-type`: an imported query does not match the query schema of this instance.
  - `::load-error-type`: an entity fails to load.
  - `::extract-error-type`: a row fails to export.
  - `::circular-dependency-error-type`: entities depend on each other in a cycle an import cannot break.
  - `::invalid-resource-path-error-type`: the path of a resource file leaves the directory of its entity."
  [:enum
   ::target-not-found-error-type
   ::unreadable-entity-error-type
   ::invalid-entity-error-type
   ::invalid-query-error-type
   ::load-error-type
   ::extract-error-type
   ::circular-dependency-error-type
   ::invalid-resource-path-error-type])
