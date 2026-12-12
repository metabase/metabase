(ns metabase.dependencies.spec
  "The dependencies spec of a model, and what it says about the model.

  A model that has a spec with a `:type` is an entity of the dependency graph, stored under that type. All the keys are
  optional:

  - `:type`, the entity type the graph stores the model's rows under, which makes the model an entity.
  - `:inlined?`, true for an entity that its dependents expand inline, such as a snippet or a measure, so that its
    dependents are all its transitive dependents, and the job computes its type first; false by default.
  - `:dependent-only?`, true for an entity that nothing depends on, such as a test. The list of unreferenced entities
    leaves it out unless the request names its type.
  - `:counts-as-use-of`, the entity types to which an edge from the entity counts as a use in the list of
    unreferenced entities. Without it, every edge from the entity counts.
  - `:subject-hydration-key`, for an entity that has a subject, such as a test: the key that hydrates a row's subject.
  - `:items`, a fn that takes the options of a dependency list (`:metabase.dependencies.items/items-opts`) and
    returns a HoneySQL query, or nil. The query selects one row for each entity of the model that the user is allowed
    to see in the dependency graph: `{:keys [entity_id name location]}`. The fn returns nil when the user is
    allowed to see none of them. The dependency graph shows no entity of a model whose spec has no `:items`.
    - `items-opts`: `{:keys [user-id is-superuser? is-data-analyst? include-archived include-personal-collections?
      include-internal? include-sample-databases? card-types]}`
    - `location`: the name of what holds the entity, such as its collection.
  - `:hydrate`, a fn of a vector of rows returning them with what `:dependencies` needs, loaded in bulk.
  - `:dependencies`, a pure fn of a hydrated row returning its dependencies as `{entity-type #{entity-id}}`, which
    makes the job compute the entity's dependencies.
  - `:analysis`, a fn of a row, whose query reads the metadata of its own database, returning the set of errors its
    analysis finds, empty when it is fine, which makes the job analyze the entity. An exception it throws is stored as
    the entity's finding, unless its `ex-data` has `:retry? true`: the job then counts a failure and analyzes the
    entity again.
  - `:analysis-hydrate`, with `:analysis`, a fn of the rows of one batch of the analysis job returning them with what
    their `:analysis` reads, loaded in bulk.
  - `:analyzed?`, with `:analysis`, a fn of no arguments returning whether the analysis job analyzes the model's
    entities now. While it returns false, the job drops their findings and statuses, and analyzes them afresh once it
    returns true.
  - `:analysis-version`, with `:analysis`, a fn of no arguments returning the version of the analysis of the model's
    entities, when it is not the version of every other analysis: the job analyzes again every entity whose finding
    an earlier version recorded.
  - `:after-dependencies`, a fn of a row and its direct dependents as `{entity-type #{entity-id}}` returning the
    dependents whose edges to the entity no longer hold, which the job drops after it stores the dependencies.

  The consumer that marks the statuses a write makes stale reads the writes of every model with a spec, through these
  plain data keys:

  - `:dependency-columns`, the columns whose update has the dependency job compute the entity's dependencies again.
  - `:dependency-column-values`, for some of those columns, a fn of the column's value returning what the dependencies
    read of it; an update that leaves that the same doesn't count.
  - `:written-with-parts?`, true for an entity whose parts are written with it and publish nothing, so that its update
    event cannot say whether they changed: every update has the dependency job compute its dependencies again.
  - `:analysis-columns`, the columns whose update has the analysis job analyze the entity again.
  - `:output-columns`, the columns whose update changes what the entities depending on the entity read.
  - `:part-of`, for a model whose rows are parts of an entity, `{:type entity-type :key column}`: the entity of the type
    whose id the column holds, or with `:via [model column]` the one whose id that column holds of the row of that
    model whose id the column holds.
  - `:part-columns`, with `:part-of`, the columns whose update changes the entity the row is a part of.
  - `:dependency-columns-of`, `{entity-type columns}`: an update of an entity of `entity-type` that changes one of
    `columns`, or any update of one written with its parts, has the dependency job compute again the dependencies of
    the entities of this model that depend on it.
  - `:dependency-columns-via`, `{entity-type {:via via-type :columns columns}}`: an update of an entity of
    `entity-type` that changes one of `columns` has the dependency job compute again the dependencies of the entities
    of this model that depend on an entity of `via-type` that depends on the updated entity.
  - `:default-schema-columns`, for the model of Databases, the columns that hold a Database's default schema, which
    the entities named by `:reads-default-schema-of` read.
  - `:analysis-columns-of`, `{entity-type columns}`: such an update has the analysis job analyze again the entities
    of this model that depend on it.
  - `:analysis-columns-upstream`, `{entity-type columns}`: such an update has the analysis job analyze again the
    entities of this model that depend on it directly or transitively, for an analysis that reads everything upstream.
  - `:analysis-database-columns`, with `:reads-default-schema-of`, the columns of a Database whose update has the
    analysis job analyze again the entities of this model that `:reads-default-schema-of` returns for it. That fn must
    then return every entity whose analysis reads one of these columns, not only those that read the default schema.
  - `:reads-default-schema-of`, a fn of Database ids returning `{entity-type #{entity-id}}`: the entities whose
    dependencies read the default schema of one of those Databases. A change of that default schema has the dependency
    job compute their dependencies again.
  - `:named-by`, a fn of a vector of rows of the model, created or deleted, returning `{entity-type #{entity-id}}`:
    every entity that names one of the rows without a foreign key, and possibly others. The dependency job computes
    their dependencies again.
  - `:usage-groups`, a fn of a vector of ids of entities of the model returning `{entity-id group}`: the group, a
    keyword, under which each counts among the dependents of what it depends on, in place of its entity type.
  - `:reported-clause`, a fn of the alias of the model's table returning Honey SQL that holds for the entities the
    findings report may name, beyond their being neither archived nor internal content."
  (:require
   [toucan2.model :as t2.model]))

(set! *warn-on-reflection* true)

(def Spec
  "The schema of a dependencies spec."
  [:map {:closed true}
   [:type                     {:optional true} :keyword]
   [:inlined?                 {:optional true} :boolean]
   [:dependent-only?          {:optional true} :boolean]
   [:counts-as-use-of         {:optional true} [:set :keyword]]
   [:subject-hydration-key    {:optional true} :keyword]
   [:items                    {:optional true} ifn?]
   [:hydrate                  {:optional true} ifn?]
   [:dependencies             {:optional true} ifn?]
   [:analysis                 {:optional true} ifn?]
   [:analysis-hydrate         {:optional true} ifn?]
   [:analysis-version         {:optional true} ifn?]
   [:analyzed?                {:optional true} ifn?]
   [:after-dependencies       {:optional true} ifn?]
   [:dependency-columns       {:optional true} [:set :keyword]]
   [:dependency-column-values {:optional true} [:map-of :keyword ifn?]]
   [:written-with-parts?      {:optional true} :boolean]
   [:analysis-columns         {:optional true} [:set :keyword]]
   [:output-columns           {:optional true} [:set :keyword]]
   [:part-of                  {:optional true} [:map {:closed true}
                                                [:type :keyword]
                                                [:key  :keyword]
                                                [:via  {:optional true} [:tuple :keyword :keyword]]]]
   [:part-columns             {:optional true} [:set :keyword]]
   [:dependency-columns-of    {:optional true} [:map-of :keyword [:set :keyword]]]
   [:dependency-columns-via   {:optional true} [:map-of :keyword [:map {:closed true}
                                                                  [:via     :keyword]
                                                                  [:columns [:set :keyword]]]]]
   [:analysis-columns-of      {:optional true} [:map-of :keyword [:set :keyword]]]
   [:analysis-columns-upstream {:optional true} [:map-of :keyword [:set :keyword]]]
   [:analysis-database-columns {:optional true} [:set :keyword]]
   [:default-schema-columns   {:optional true} [:set :keyword]]
   [:reads-default-schema-of  {:optional true} ifn?]
   [:named-by                 {:optional true} ifn?]
   [:usage-groups             {:optional true} ifn?]
   [:reported-clause          {:optional true} ifn?]])

(defmulti spec
  "The dependencies spec of `model`, or nil when the dependency graph reads nothing of the model."
  {:arglists '([model])}
  identity)

(defmethod spec :default [model]
  (when (and (qualified-keyword? model) (= "model" (namespace model)))
    (try
      (t2.model/resolve-model model)
      (catch Exception _ nil))
    (when-not (= (get-method spec model) (get-method spec :default))
      (spec model))))
