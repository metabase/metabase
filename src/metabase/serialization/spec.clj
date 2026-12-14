(ns metabase.serialization.spec
  "The serialization spec of a model, and what it says about the model.

  A spec is a map of:

  - `:schema`, the schema of an exported entity; dev and test check every export against it.
  - `:schema-version`, optional, a positive integer: the version of the shape of the model's entities. An entity whose
    `schema_version` is greater than its model's on an instance, 0 when its spec declares none or the instance does
    not know the model, is too new for that instance, and an import skips it with a warning. Raise it when an older
    Metabase would reject the new shape, or load it and drop data. The spec of a child model stored in its parent's
    file may not declare one: such entities have no `:serdes/meta` of their own, so a change to a child's shape raises
    its parent's version.
  - `:version-schemas`, required with `:schema-version` and allowed only with it: a map from each older version that an
    export may write to the closed schema of the entities that version reads, with an entry for 0. An export writes into
    the `:serdes/meta` of an entity, as `schema_version`, the lowest of these versions whose schema matches the entity
    normalized by `:schema` with a `:serdes/meta` of its model alone, none for 0, and `:schema-version` when no schema
    matches.
  - `:copy`, the columns exported and imported as they are.
  - `:skip`, the columns that are not serialized (`:id`, `:created_at` and `:updated_at` never are).
  - `:transform`, a map from a column to its transform, `{:export f :import g}`, where `f` and `g` are fns of the
    store, the batch (rows on export, entities on import), the column's values in that batch, and the import options
    (empty on export), returning the transformed values in the same order. An `:as` key exports the column under
    another key. A transform with `:fk`, a model, holds the ids of rows of that model, as `fk-transform` sets it. A
    transform with no `:export` is never exported. A transform with `:validates-query?` imports a query that it
    validates against the query schema itself, so an import leaves its column out of the check of the entity
    against `:schema`.
  - `:defaults`, the default `true` or `false` of boolean columns. An export leaves out the columns that are nil or at
    their default, and an import sets each column the spec copies or exports that an entity lacks to its default, or
    to nil.
  - `:identity`, the columns whose values make the ref of a row, which finds the row an imported row updates,
    `[:entity_id]` by default (see [[metabase.serialization.protocol/select-by-refs]]).
  - `:children`, the map from a key to a child model whose rows the rows of this model own, which they export nested
    under that key and load with, deleting the children a loaded entity no longer holds. After an import writes the
    children of a batch, it calls the `:update!` of the model once with the rows `{pk id}` of the parents whose
    children, at any depth, it inserted, updated or deleted, so that the parent learns of the change.
  - `:parent`, for a child model, `{:model parent-model :key column :order key-fn :import-only? bool}`: `column` holds
    the primary key of the parent, `key-fn` sorts the children nested in its entity, and with `:import-only?` the
    children export as entities of their own and load nested only from older exports.

  And, all optional, the fns a model needs beyond the columns, each a default when absent:

  - `:storage-paths`, `(fn [entities ctx])`, the storage path of each of `entities` (see
    [[metabase.serialization.storage/storage-paths]]), by default the one of its collection.
  - `:resource-paths`, `(fn [entity])`, the paths of the files stored next to the file of `entity`, by default none.
  - `:export-dependencies`, `(fn [rows])`, the set of `[model id]` each of `rows` depends on, by default none.
  - `:import-dependencies`, `(fn [entities])`, the set of `[model ref]` each of `entities` depends on, by default none.
  - `:loaded-entities`, `(fn [entities])`, the entities an import loads, so a model can leave out the shapes of older
    exports it no longer loads, by default all of them.
  - `:before-load`, `(fn [items])`, the load items to load (see [[metabase.serialization.load/before-load]]), by
    default all of them as they are.
  - `:after-load`, `(fn [items])`, the side effects of loading `items`, by default none.
  - `:entity-ref`, `(fn [entity])`, the ref of `entity`, by default made of the exported values of its `:identity`.
  - `:rows-by-refs`, `(fn [refs columns])`, the map from each of the set `refs` to the oldest row of the app DB with
    that ref, with only `columns` unless nil, by default found by entity id.
  - `:rows-by-parent-pks`, `(fn [parent-pks columns])`, the rows of the app DB, with `columns`, whose parent has its
    primary key in `parent-pks`, a batch of them, by default those whose `:parent` `:key` column holds one of them.

  And, required, the write functions of the model, so an import writes a model the way the product does:

  - `:insert!`, `(fn [rows])`, inserts `rows` and returns the inserted instances, in any order; a row it leaves out
    is not loaded, and neither are its children.
  - `:update!`, `(fn [rows])`, updates rows, each of `rows` holding a primary key and the columns to change, and
    returns the rows it updated, in any order, each with its primary key; a row it leaves out counts as not loaded.
  - `:delete!`, `(fn [pks])`, deletes the rows with the primary keys `pks`. An import deletes only child rows; remote
    sync deletes the rows its repository no longer holds.

  A method of [[spec]] returns a literal map whose fns are references to fns defined elsewhere, which keeps reading a
  spec cheap."
  (:require
   [metabase.util.malli.registry :as mr]
   [toucan2.model :as t2.model]))

(set! *warn-on-reflection* true)

(defmulti spec
  "The serialization spec of `model`, or nil when the model is not serialized."
  {:arglists '([model])}
  identity)

(defmethod spec :default [model]
  (when (and (qualified-keyword? model) (= "model" (namespace model)))
    (try
      (t2.model/resolve-model model)
      (catch Exception _ nil))
    (when-not (= (get-method spec model) (get-method spec :default))
      (spec model))))

(mr/def ::transform
  "A transform of a column of a spec."
  [:map {:closed true}
   [:export           {:optional true} ifn?]
   [:import           {:optional true} ifn?]
   [:as               {:optional true} :keyword]
   [:fk               {:optional true} :keyword]
   [:validates-query? {:optional true} :boolean]])

(mr/def ::parent
  "The `:parent` of the spec of a child model."
  [:map {:closed true}
   [:model        :keyword]
   [:key          :keyword]
   [:order        {:optional true} ifn?]
   [:import-only? {:optional true} :boolean]])

(defn- version-schemas-below-schema-version?
  [{:keys [schema-version version-schemas]}]
  (or (empty? version-schemas)
      (and schema-version (every? #(< % schema-version) (keys version-schemas)))))

(defn- version-0-schema-with-schema-version?
  [{:keys [schema-version version-schemas]}]
  (or (nil? schema-version) (contains? version-schemas 0)))

(defn- nested-child-with-schema-version?
  [{:keys [parent] :as spec}]
  (and (some? (:schema-version spec)) parent (not (:import-only? parent))))

(mr/def ::spec
  "The serialization spec of a model."
  [:and
   [:map {:closed true}
    [:schema              some?]
    [:schema-version      {:optional true} pos-int?]
    [:version-schemas     {:optional true} [:map-of nat-int? some?]]
    [:copy                {:optional true} [:sequential :keyword]]
    [:skip                {:optional true} [:sequential :keyword]]
    [:transform           {:optional true} [:map-of :keyword ::transform]]
    [:defaults            {:optional true} [:map-of :keyword :boolean]]
    [:identity            {:optional true} [:sequential {:min 1} :keyword]]
    [:children            {:optional true} [:map-of :keyword :keyword]]
    [:parent              {:optional true} ::parent]
    [:storage-paths       {:optional true} fn?]
    [:resource-paths      {:optional true} fn?]
    [:export-dependencies {:optional true} fn?]
    [:import-dependencies {:optional true} fn?]
    [:loaded-entities     {:optional true} fn?]
    [:before-load         {:optional true} fn?]
    [:after-load          {:optional true} fn?]
    [:insert!             fn?]
    [:update!             fn?]
    [:delete!             fn?]
    [:entity-ref          {:optional true} fn?]
    [:rows-by-refs        {:optional true} fn?]
    [:rows-by-parent-pks  {:optional true} fn?]]
   [:fn {:error/message "a child stored in its parent's file may not declare :schema-version; raise its parent's"}
    (complement nested-child-with-schema-version?)]
   [:fn {:error/message ":version-schemas requires :schema-version, and may hold only versions below it"}
    version-schemas-below-schema-version?]
   [:fn {:error/message ":schema-version requires a schema for version 0 in :version-schemas"}
    version-0-schema-with-schema-version?]])

(defn spec-of
  "The serialization spec of `model`, throwing when it has none."
  [model]
  (or (spec model)
      (throw (ex-info (str "No serialization spec defined for model " model) {:model model}))))

(defn schema
  "The `:schema` of the spec of `model`, throwing when it has none."
  [model]
  (or (:schema (spec-of model))
      (throw (ex-info (format "No :schema in the serialization spec of %s" model) {:model model}))))

(defn copy-columns
  "The `:copy` columns of the spec of `model`."
  [model]
  (:copy (spec-of model)))

(defn skip-columns
  "The `:skip` columns of the spec of `model`."
  [model]
  (:skip (spec-of model)))

(defn transforms
  "The `:transform` of the spec of `model`, the map from a column to its transform."
  [model]
  (:transform (spec-of model)))

(defn defaults
  "The `:defaults` of the spec of `model`, the map from a boolean column to its default."
  [model]
  (:defaults (spec-of model)))

(defn- call
  "What the fn under `k` in the spec of `model` returns for `args`, or `default` returns for them when the spec has none."
  [model k default & args]
  (apply (or (get (spec model) k) default) args))

(defn storage-paths
  "The storage path of each of `entities` of `model` by the `:storage-paths` of its spec, or by `default`, a fn of the
  same arguments."
  [model entities ctx default]
  (call model :storage-paths default entities ctx))

(defn resource-paths
  "The paths of the files stored next to the file of `entity`, an entity of `model`, by the `:resource-paths` of its
  spec, none by default."
  [model entity]
  (call model :resource-paths (constantly nil) entity))

(defn export-dependencies
  "The set of `[model id]` each of `rows` of `model` depends on, by the `:export-dependencies` of its spec, none by
  default."
  [model rows]
  (call model :export-dependencies #(mapv (constantly #{}) %) rows))

(defn import-dependencies
  "The set of `[model ref]` each of `entities` of `model` depends on, by the `:import-dependencies` of its spec, none
  by default."
  [model entities]
  (call model :import-dependencies #(mapv (constantly #{}) %) entities))

(defn loaded-entities
  "The `entities` of `model` an import loads, by the `:loaded-entities` of its spec, all of them by default."
  [model entities]
  (call model :loaded-entities identity entities))

(defn before-load
  "The load `items` of `model` to load, by the `:before-load` of its spec, the items as they are by default."
  [model items]
  (call model :before-load identity items))

(defn after-load
  "Runs the side effects of loading `items` of `model` by the `:after-load` of its spec, none by default."
  [model items]
  (call model :after-load (constantly nil) items)
  nil)

(defn entity-ref
  "The ref of `entity`, an entity of `model`, by the `:entity-ref` of its spec, or by `default`, a fn of the entity."
  [model entity default]
  (call model :entity-ref default entity))

(defn rows-by-refs
  "The map from each of `refs` to the row of `model` with that ref, with only `columns` unless nil, by the
  `:rows-by-refs` of its spec, or by `default`, a fn of the same arguments."
  [model refs columns default]
  (call model :rows-by-refs default refs columns))

(defn rows-by-parent-pks
  "The rows of `model`, with `columns`, whose parent has its primary key in `parent-pks`, by the `:rows-by-parent-pks`
  of its spec, or by `default`, a fn of the same arguments."
  [model parent-pks columns default]
  (call model :rows-by-parent-pks default parent-pks columns))

(defn insert!
  "Insert `rows` of `model` with the `:insert!` of its spec, returning what that returns."
  [model rows]
  ((:insert! (spec-of model)) (vec rows)))

(defn update!
  "Update rows of `model` with `rows` with the `:update!` of its spec, returning what that returns."
  [model rows]
  ((:update! (spec-of model)) (vec rows)))

(defn delete!
  "Delete the rows of `model` whose primary key is in `pks` with the `:delete!` of its spec, returning what that
  returns."
  [model pks]
  ((:delete! (spec-of model)) (vec pks)))

(defn identity-columns
  "The `:identity` columns of the spec of `model`, `[:entity_id]` by default."
  [model]
  (or (:identity (spec model)) [:entity_id]))

(defn primary-key
  "The primary key column of `model`, which must have exactly one."
  [model]
  (let [pks (t2.model/primary-keys model)]
    (when-not (= 1 (count pks))
      (throw (ex-info (format "Serialization needs a single primary key column, and %s has %s" model (pr-str pks))
                      {:model model :primary-keys pks})))
    (first pks)))

(defn parent
  "The `:parent` of the spec of `model`, `{:model parent-model :key column :order key-fn}`, or nil."
  [model]
  (:parent (spec model)))

(defn children
  "The `:children` of the spec of `model`, the map from the key its entity nests them under to each child model."
  [model]
  (:children (spec model)))

(defn columns
  "The columns an export of `model` selects: its primary key and the columns its spec copies or exports."
  [model]
  (into [] (distinct) (concat [(primary-key model)]
                              (copy-columns model)
                              (keep (fn [[k t]] (when (:export t) k)) (transforms model)))))
