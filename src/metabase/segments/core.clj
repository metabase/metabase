(ns metabase.segments.core
  "API namespace for the `metabase.segments` module."
  (:require
   [metabase.segments.db]
   [potemkin :as p]))

(p/import-vars
 [metabase.segments.db
  segment-ids-of-databases])
