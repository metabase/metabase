(ns metabase.transform-table-remapping.settings
  "Settings of table remapping: the global switch, and where the replacement tables of each database go."
  (:require
   [metabase.settings.core :refer [defsetting]]
   [metabase.util.i18n :refer [deferred-tru]]))

(set! *warn-on-reflection* true)

(defsetting transform-table-remapping-enabled
  (deferred-tru "Whether transforms write to a replacement table instead of their target table. Only for development instances and CI: on other instances, use worktrees, where table remapping is always on. While this setting is on, everyone''s queries that read a target table read its replacement, if it has one. A transform can then run only if its target database has both `database-transform-table-remapping-enabled` and `database-transform-table-remapping-schema` set. Turning this off doesn''t delete the replacement tables.")
  :type       :boolean
  :default    false
  :feature    :transform-table-remapping
  :visibility :admin-write-authed-read
  :export?    false
  :audit      :getter)

(defsetting database-transform-table-remapping-enabled
  (deferred-tru "Whether transforms can write to replacement tables in this database while table remapping is on. This also needs a schema in `database-transform-table-remapping-schema`. Turning this off doesn''t delete existing table remappings, and queries still read their replacement tables.")
  :type           :boolean
  :default        false
  :feature        :transform-table-remapping
  :driver-feature :schemas
  :visibility     :authenticated
  :export?        false
  :database-local :only)

(defsetting database-transform-table-remapping-schema
  (deferred-tru "The schema for new replacement tables in this database. A transform run creates the schema when it doesn''t exist. Changing this setting doesn''t affect existing table remappings, which keep their schema.")
  :type           :string
  :encryption     :no
  :feature        :transform-table-remapping
  :driver-feature :schemas
  :visibility     :authenticated
  :export?        false
  :database-local :only)
