(ns metabase.warehouse-schema.core
  "API namespace for the warehouse-schema module."
  (:require
   [metabase.warehouse-schema.db]
   [metabase.warehouse-schema.models.workspace-copy]
   [potemkin :as p]))

(comment
  metabase.warehouse-schema.db/keep-me
  metabase.warehouse-schema.models.workspace-copy/keep-me)

(p/import-vars
 [metabase.warehouse-schema.db
  field-fk-target-column
  settings-fk-target-column
  targeting-field-ids-query
  user-renamed-field-names]
 [metabase.warehouse-schema.models.workspace-copy
  delete-copies-of-databases!
  replace-table-copy!])
