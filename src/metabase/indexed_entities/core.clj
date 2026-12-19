(ns metabase.indexed-entities.core
  "API namespace for the indexed-entities module."
  (:require
   [metabase.indexed-entities.models.record-index]
   [potemkin :as p]))

(comment metabase.indexed-entities.models.record-index/keep-me)

(p/import-vars
 [metabase.indexed-entities.models.record-index
  check-search-indexable-field
  value-for-pk])
