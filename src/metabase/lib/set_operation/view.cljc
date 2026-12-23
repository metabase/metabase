(ns metabase.lib.set-operation.view
  "A workable query-view of a set-operation branch (see [[query-for-branch]])."
  (:require
   [metabase.util.performance :as perf]))

(defn query-for-branch
  "A workable query for a `branch` of `query`'s set-operation, with `query`'s `:database`, `:lib/metadata` and CTEs
  attached so the branch can be resolved in isolation."
  [query branch]
  (cond-> (merge (perf/select-keys query [:database :lib/metadata]) branch)
    (seq (:ctes query)) (update :ctes #(into (vec (:ctes query)) %))))
