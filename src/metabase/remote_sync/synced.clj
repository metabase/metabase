(ns metabase.remote-sync.synced
  "Which models remote sync syncs, how it names their rows, and whether those rows can be written, which synced rows
  can't in a worktree that keeps synced content read-only."
  (:require
   [metabase.premium-features.defenterprise :refer [defenterprise]]
   [metabase.remote-sync.spec :as remote-sync.spec]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]))

(set! *warn-on-reflection* true)

(defn synced-models
  "The models with a remote sync spec."
  []
  (sort (keys (methods remote-sync.spec/spec))))

(defn exported-models
  "The synced models whose rows export to files of their own, not nested in the entities of another synced model."
  []
  (let [children (into #{} (mapcat #(vals (serialization/children %))) (synced-models))]
    (filterv #(not (children %)) (synced-models))))

(defn synced-name
  "The name for people of `entity`, an exported entity of `model`, or nil."
  [model entity]
  ((:name (remote-sync.spec/spec model) :name) entity))

(defenterprise current-worktree-read-only?
  "Whether remote sync keeps the rows it syncs read-only in the worktree the current thread works in, which it never
  does without remote sync."
  metabase-enterprise.remote-sync.settings
  []
  false)

(defenterprise synced-content-official?
  "Whether synced content is the official content, in place of Official collections and verified content.
  Without the `:remote-sync` feature it is false."
  metabase-enterprise.remote-sync.settings
  []
  false)

(mu/defn synced-changes? :- :boolean
  "Whether `changes` to `instance` of `model` change a column an export of it holds."
  [model    :- :keyword
   instance :- [:fn map?]
   changes  :- [:fn map?]]
  (boolean (some (fn [[k v]] (not= v (get instance k)))
                 (select-keys changes (serialization/columns model)))))
