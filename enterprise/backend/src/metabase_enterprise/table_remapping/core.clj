(ns metabase-enterprise.table-remapping.core
  "Points SQL at the replacements of remapped tables."
  (:require
   [metabase-enterprise.table-remapping.sql]
   [potemkin :as p]))

(comment metabase-enterprise.table-remapping.sql/keep-me)

(p/import-vars
 [metabase-enterprise.table-remapping.sql
  rewrite-sql
  table-replacements])
