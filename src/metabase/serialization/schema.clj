(ns metabase.serialization.schema
  "Schemas of serialization that other namespaces and modules can use."
  (:require
   [metabase.util.malli.registry :as mr]))

(mr/def ::error-type
  "The `:type` in the ex-data of each error of [[metabase.serialization.error]]:

  - `::read-error`: a file does not read.
  - `::duplicate-entity`: a file holds the same entity as another file.
  - `::schema-error`: an entity, or a query in it, does not match its schema.
  - `::load-error`: an entity fails to load.
  - `::circular-dependency`: entities are in a dependency cycle that an import cannot break.
  - `::extract-error`: a row fails to export.
  - `::missing-entity`: a referenced row does not exist."
  [:enum
   ::read-error
   ::duplicate-entity
   ::schema-error
   ::load-error
   ::circular-dependency
   ::extract-error
   ::missing-entity])
