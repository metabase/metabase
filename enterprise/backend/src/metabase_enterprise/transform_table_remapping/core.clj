(ns metabase-enterprise.transform-table-remapping.core
  "The enterprise side of [[metabase.transform-table-remapping.core]]."
  (:require
   [metabase-enterprise.transform-table-remapping.db :as transform-table-remapping.db]
   [metabase.premium-features.core :refer [defenterprise]]))

(set! *warn-on-reflection* true)

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`. Doesn't need the feature, because remappings
  outlive a license that had it."
  :feature :none
  [database-id]
  (transform-table-remapping.db/remapped-in-any-worktree? database-id))
