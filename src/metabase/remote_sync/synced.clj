(ns metabase.remote-sync.synced
  "Which models remote sync syncs, how it names their rows, and whether those rows can be written, which synced rows
  can't in a worktree that keeps synced content read-only."
  (:require
   [metabase.app-db.core :as mdb]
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

(defn repository-entity
  "`entity`, an entity of `model` read from a repository, with what being in the repository says about it, such as that
  a Collection is synced."
  [model entity]
  ((:repository-entity (remote-sync.spec/spec model) identity) entity))

(defn after-pull-synced-opts
  "The `::metabase.remote-sync.schema/synced-filter-opts` that a pull loading the entities with the keys `loaded`, each
  `[model ref]`, turns on, as a map."
  [loaded]
  (into {}
        (keep (fn [[model ks]]
                (when-let [model-opts (:after-pull-synced-opts (remote-sync.spec/spec model))]
                  (model-opts (map second ks)))))
        (group-by first loaded)))

(defenterprise current-worktree-read-only?
  "Whether remote sync keeps the rows it syncs read-only in the worktree the current thread works in, which it never
  does without remote sync."
  metabase-enterprise.remote-sync.settings
  []
  false)

(defenterprise library-synced?
  "Whether the Library syncs, and with it snippets, the glossary and the actions that belong to no model, which it does
  without the `:remote-sync` feature. It reads the app DB, so call it once for a list of rows."
  metabase-enterprise.remote-sync.settings
  []
  true)

(defenterprise transforms-synced?
  "Whether transforms sync, and with them their folders, tags and tests, and Python libraries, which they do without the
  `:remote-sync` feature."
  metabase-enterprise.remote-sync.settings
  []
  true)

(defn transforms-writable?
  "Whether remote sync leaves transforms writable in the worktree the current thread works in: not where synced content
  is read-only and transforms sync, which they always do in a worktree other than the default one."
  []
  (not (and (current-worktree-read-only?)
            (or (mdb/non-default-worktree?) (transforms-synced?)))))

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
