(ns metabase.queries.card-schema
  "The `:model/Card` columns that have to be SELECTed together for the `:card_schema` upgrade to run, plus the
  helpers that project them.

  This namespace is deliberately tiny. `metabase.queries.core` pulls in most of the `queries` module, and the
  low-level `db.clj` namespaces that need these helpers sit *below* it in the load graph — requiring the module's
  main API namespace from them is a cyclic load. Nothing here needs more than Toucan.")

(def current-card-schema-version
  "Latest schema version number. This is an increasing integer stored in each card's `:card_schema` column.
  It is used to guide `after-select` logic in how to modernize a card correctly.

  `20` is the \"legacy\" version - that was the default value given to all cards that existed when the `card_schema`
  column was added.

  Update process:
  - Increment this number.
  - Update `before-insert` and `before-update` if necessary, so they are storing upgraded cards.
  - Add a new [[metabase.queries.models.card/upgrade-card-schema-to]] implementation, that upgrades the immediately previous version to your new
    version.

  The core `after-select` logic compares each row's `card_schema` and runs the upgrade functions for all versions up to
  and including [[current-card-schema-version]]."
  24)

(def schema-governed-columns
  "The columns of `:model/Card` whose stored representation is relevant to `:card_schema`. These columns must be
  read together, and will be written back together.

  Reading any one of them is what arms the upgrade: a projection that names none of them has nothing an upgrade
  could change, so it is free to SELECT whatever narrow set of columns it likes.

  Keep this in sync when adding an upgrade that rewrites a new column."
  #{:dataset_query :result_metadata :dimensions :dimension_mappings})

(def schema-upgrade-triggers
  "Every column a [[metabase.queries.models.card/upgrade-card-schema-to]] implementation reads or writes. A SELECT
  naming any [[schema-governed-columns]] must include all of these, or the upgrade cannot run correctly.

  Beyond the governed columns themselves this is:

  - `:card_schema`, the version marker that says which upgrades still have to run. It is not a governed
    representation, so selecting it alone must not demand the rest of the set.
  - `:type`, read by the upgrade to 24 to recognize a metric. It is never written by an upgrade, but leaving it out
    is worse than an error: the upgrade silently skips the card and still stamps it as current.

  Keep this in sync with the columns read by the [[metabase.queries.models.card/upgrade-card-schema-to]]
  implementations."
  (conj schema-governed-columns :card_schema :type))

(def ^:private schema-select-columns
  "The `[modelable & columns]` projection [[selection]] SELECTs with: `:id` and `:entity_id`, so callers can key and
  identify the rows they get back, plus every [[schema-upgrade-triggers]] column."
  (into [:id :entity_id] schema-upgrade-triggers))

(def ^:private base-selection
  (into [:model/Card] schema-select-columns))

(defn selection
  "Returns a `[:model/Card columns...]` projection with all the query-related fields (see [[schema-upgrade-triggers]])
  plus `:id` and similar.

  Accepts an optional seq of extra columns to include."
  ([] base-selection)
  ([extras]
   (into base-selection extras)))
