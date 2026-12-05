(ns metabase.remote-sync.spec
  "The multimethod through which each model says how remote sync syncs it.")

(defmulti spec
  "How remote sync syncs `model`: `:synced-items`, required unless the model is a SerDes child, whose rows show within their
  parent's, a fn of primary keys returning those rows of the model, hydrated with what the UI shows of them, such as
  their collection and its ancestors; and, all optional, `:name`, a fn of an exported entity returning its name for
  people, `:name` by default; `:synced-filter-clause`, a fn of a table alias and the
  `::metabase.remote-sync.schema/synced-filter-opts` returning the HoneySQL where-clause over the columns of the
  model's table, so aliased, selecting the rows it syncs, all of them by default; and `:built-in-filter-clause`, the
  same for the rows every instance has with the same entity id, which synced content can depend on without syncing
  them, none by default; and `:ensure-built-ins`, a fn of no arguments creating those of the built-in rows, which the
  main app's migrations create, that the remote sync worktree this thread works in lacks; and `:hand-written?`, a fn
  of an entity read from a file, true when people write files like it by hand, which remote sync then compares by what
  they hold rather than by their text, so that one in another layout than the export's, or with a key the export
  leaves out, isn't a change, false by default; and `:hand-written-ignored-keys`, the keys of such an entity that its
  import ignores, which that comparison leaves out too, none by default."
  {:arglists '([model])}
  identity)
