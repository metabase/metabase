(ns metabase.table-remapping.core
  "Table remapping: queries in a worktree read a replacement table in place of the table they name. The default worktree
  has no remappings."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`. OSS has no remappings."
  metabase-enterprise.table-remapping.core
  [_database-id]
  false)
