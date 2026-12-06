(ns metabase.remote-sync.spec
  "The multimethod through which each model says how remote sync syncs it, and the functions that return the HoneySQL
  of a model's spec."
  (:require
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.util.malli :as mu]))

(defmulti spec
  "How remote sync syncs `model`: `:synced-items`, required unless the model is a SerDes child, whose rows show within
  their parent's, a fn of primary keys returning those rows of the model, hydrated with what the UI shows of them, such
  as their collection and its ancestors; `:synced-ids-query`, required, a fn of no arguments returning the HoneySQL
  query, marked `^:allow-subquery`, of the primary key, as `:id`, of each row remote sync syncs, joining the rows that
  decide it; and, all optional, `:name`, a fn of an exported entity returning its name for people, `:name` by default;
  `:synced-filter-clause`, a fn of a table alias and [[::remote-sync.schema/synced-filter-opts]] returning the HoneySQL
  condition over the columns of the model's table, so aliased, that the rows remote sync syncs meet, or with
  `:built-in?` that the rows every instance has with the same entity id meet, nil for none, which the synced ids
  queries of the models joining it use; and `:ensure-built-ins`, a fn of no arguments creating those of the built-in
  rows, which the main app's migrations create, that the remote sync worktree this thread works in lacks."
  {:arglists '([model])}
  identity)

(mu/defn synced-filter-clause :- [:maybe [:fn vector?]]
  "The HoneySQL condition over the columns of the table of `model` aliased `alias` that the rows remote sync syncs meet,
  or with `:built-in?` that the rows every instance has meet, nil when its spec sets none."
  [model :- :keyword
   alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (when-let [clause (:synced-filter-clause (spec model))]
    (clause alias opts)))

(mu/defn synced-ids-query :- [:fn map?]
  "The HoneySQL query of the primary key, as `:id`, of each row of `model` that remote sync syncs, from its spec."
  [model :- :keyword]
  (if-let [query (:synced-ids-query (spec model))]
    (query)
    (throw (ex-info "The remote sync spec of the model gives no synced ids query" {:model model}))))
