(ns metabase-enterprise.table-remapping.core
  "API namespace for the `metabase-enterprise.table-remapping` module."
  (:require
   [metabase-enterprise.table-remapping.sql]
   [potemkin :as p]))

(comment metabase-enterprise.table-remapping.sql/keep-me)

(p/import-vars
 [metabase-enterprise.table-remapping.sql
  rewrite-sql
  table-replacements])
