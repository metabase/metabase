(ns metabase-enterprise.table-remapping.core
  "The enterprise side of [[metabase.table-remapping.core]]."
  (:require
   [metabase-enterprise.table-remapping.db :as table-remapping.db]
   [metabase.premium-features.core :refer [defenterprise]]))

(set! *warn-on-reflection* true)

(defenterprise remapped-in-any-worktree?
  "Whether any worktree remaps a table of the Database with `database-id`."
  :feature :table-remapping
  [database-id]
  (table-remapping.db/remapped-in-any-worktree? database-id))
