(ns metabase.warehouse-schema.core
  "API namespace for the warehouse-schema module."
  (:require
   [metabase.warehouse-schema.db]
   [potemkin :as p]))

(comment
  metabase.warehouse-schema.db/keep-me)

(p/import-vars
 [metabase.warehouse-schema.db
  field-fk-target-column
  settings-fk-target-column
  table
  table-in-default-worktree
  targeting-field-ids-query
  user-renamed-field-names])
