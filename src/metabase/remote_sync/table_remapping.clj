(ns metabase.remote-sync.table-remapping
  "The replacements that a remote sync worktree has for some Tables, which the enterprise remote sync module keeps."
  (:require
   [metabase.premium-features.defenterprise :refer [defenterprise]]))

(set! *warn-on-reflection* true)

(defenterprise ensure-replacement!
  "The Table that runs in the current worktree write in place of `original`, a stored Table, as it is stored. The first
  call creates it and makes the content of the worktree refer to it. Returns nil in the default worktree, and in OSS."
  metabase-enterprise.remote-sync.table-remapping
  [_original]
  nil)
