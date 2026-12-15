(ns metabase.queries.card-schema
  "The `:model/Card` columns that have to be SELECTed together for the `:card_schema` upgrade to run, plus the
  helpers that project them.

  This namespace is deliberately tiny. `metabase.queries.core` pulls in most of the `queries` module, and the
  low-level `db.clj` namespaces that need these helpers sit *below* it in the load graph — requiring the module's
  main API namespace from them is a cyclic load. Nothing here needs more than Toucan.")

(def schema-governed-columns
  "The columns of `:model/Card` whose stored representation is relevant to `:card_schema`. These columns must be
  read together, and will be written back together.

  Reading any one of them is what arms the upgrade: a projection that names none of them has nothing an upgrade
  could change, so it is free to SELECT whatever narrow set of columns it likes.

  Keep this in sync when adding an upgrade that rewrites a new column."
  #{:dataset_query :result_metadata})

(def schema-upgrade-triggers
  "The columns that a SELECT naming any [[schema-governed-columns]] must include, or the upgrade cannot run: the
  governed columns themselves, and `:card_schema`, the version marker that says which upgrades still have to run.
  `:card_schema` is not a governed representation, so selecting it alone does not demand the rest of the set."
  (conj schema-governed-columns :card_schema))

(def ^:private schema-select-columns
  "The `[modelable & columns]` projection [[selection]] SELECTs with: `:id` and `:entity_id`, so callers can key and
  identify the rows they get back, `:type`, so they know what kind of Card each is, and every
  [[schema-upgrade-triggers]] column."
  (into [:id :entity_id :type] schema-upgrade-triggers))

(def ^:private base-selection
  (into [:model/Card] schema-select-columns))

(defn selection
  "Returns a `[:model/Card columns...]` projection with all the query-related fields (see [[schema-upgrade-triggers]])
  plus `:id` and similar.

  Accepts an optional seq of extra columns to include."
  ([] base-selection)
  ([extras]
   (into base-selection extras)))
