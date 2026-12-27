(ns metabase.transform-table-remapping.settings
  "Settings of table remapping."
  (:require
   [metabase.settings.core :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru]]))

(set! *warn-on-reflection* true)

(defsetting transform-table-remapping-enabled
  (deferred-tru "Whether transforms write to a replacement table instead of their target table. While this is on, everyone''s queries that read a target table read its replacement, if it has one. A transform can then run only if its target database has both `database-transform-table-remapping-enabled` and `database-transform-table-remapping-schema` set. Turning this off doesn''t delete the replacement tables.")
  :type       :boolean
  :default    false
  :feature    :transform-table-remapping
  :visibility :admin-write-authed-read
  :export?    false
  :audit      :getter)
