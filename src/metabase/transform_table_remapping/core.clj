(ns metabase.transform-table-remapping.core
  "Table remapping: transforms write to a replacement of their target table, and queries read the replacement in place
  of the table they name."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`. OSS has no remappings."
  metabase-enterprise.transform-table-remapping.core
  [_database-id]
  false)
