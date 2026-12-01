(ns metabase-enterprise.data-testing.permissions
  "The permission rule of test suites and test fixtures, which remote sync syncs in full: a user who may enter Data
  Studio reads every one, and changes them unless remote sync keeps synced content read-only."
  (:require
   [metabase.api.common :as api]
   [metabase.remote-sync.core :as remote-sync]))

(set! *warn-on-reflection* true)

(defn may-read?
  "Whether the current user may read test suites and test fixtures."
  []
  (boolean (api/entitled-data-analyst?)))

(defn may-change?
  "Whether the current user may create, change, or delete test suites and test fixtures."
  []
  (and (may-read?)
       (not (remote-sync/read-only?))))

(defn hydrate-can-read
  "`rows` with `k` in the metadata of each, set to whether the current user may read it, for `t2/batched-hydrate` of
  `:can_read`."
  [k rows]
  (let [answer (may-read?)]
    (mapv #(vary-meta % assoc k answer) rows)))

(defn hydrate-can-write
  "`rows` with `k` set on each to whether the current user may change or delete it, for `t2/batched-hydrate` of
  `:can_write`."
  [k rows]
  (let [answer (may-change?)]
    (mapv #(assoc % k answer) rows)))
