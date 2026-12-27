(ns metabase.remote-sync.transform-remapping
  "Creates the table remappings of transforms that run in a worktree. OSS creates none."
  (:require
   [metabase.premium-features.core :refer [defenterprise]]))

(defenterprise transform-remapping-database-ids
  "Those of `database-ids` whose Database creates remappings for transforms that run in a worktree. OSS has none."
  metabase-enterprise.remote-sync.transform-remapping
  [_database-ids]
  #{})

(defenterprise create-transform-remapping!
  "Remap the table `table-name` in `schema` of the Database with `database-id` to a table of the current worktree's
  own. Returns the replacement as `{:schema ... :name ...}`, or nil when the settings of the Database allow no
  remapping. OSS returns nil."
  metabase-enterprise.remote-sync.transform-remapping
  [_database-id _schema _table-name]
  nil)
