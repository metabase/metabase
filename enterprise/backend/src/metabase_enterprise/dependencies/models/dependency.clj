(ns metabase-enterprise.dependencies.models.dependency
  (:require
   [clojure.set :as set]
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.schema :as dependencies.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.graph.core :as graph]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [potemkin :as p]
   [toucan2.core :as t2]))

(def current-dependency-analysis-version
  "Current version of the dependency analysis logic.
  This should be incremented when the dependency analysis logic changes.

  Version history:
  - 1: Initial version
  - 2: Added implicitly joined tables
  - 3: Added segments
  - 4: Tracked unreferenced and broken entities
  - 5: Added the source tables of Python transforms
  - 6: Enabled native entity validation
  - 7: Native queries depend on the cards they reference but no longer on those cards' tables, and record whether
       they name tables that match nothing
  - 8: Cards and dashboards depend on the cards and measures their dynamic goals read
  - 9: Native SQL: `FROM (a)` reads `a`, a join in parentheses yields its tables' columns, and the name after a lock's
       `OF` is not a table
  - 10: Native SQL: the table an INSERT, UPDATE, DELETE or MERGE writes is not taken for a CTE of its name, except in
        T-SQL and MySQL, and CTE names are matched as the dialect matches them
  - 11: A metric created before v64 that stores no dimension list no longer depends on the tables reached through its
        foreign keys, since its default list holds only the columns of its own table and its joins"
  11)

(methodical/defmethod t2/table-name :model/Dependency [_model] :dependency)

(derive :model/Dependency :metabase/model)
(derive :model/Dependency :hook/worktree-id)

(t2/deftransforms :model/Dependency
  {:from_entity_type mi/transform-keyword
   :to_entity_type mi/transform-keyword})

(mr/def ::entity-with-id
  "Any map with an optional `:id`, whatever else it holds."
  [:map {:description "a Toucan, metadata, or user-supplied entity"}
   [:id {:optional true} [:maybe ::deps.dependency-types/entity-id]]])

(def ^:private EntitiesMap
  "Entities as `{entity-type [entity-or-id]}`, nil for none of a type: each one an entity ID, or a map whose `:id` is
  one (skipped when nil), such as a Toucan entity, a `MetadataProvider` entity, or user input."
  [:map-of
   ::deps.dependency-types/dependency-types
   [:maybe
    [:or
     [:sequential [:or ::deps.dependency-types/entity-id ::entity-with-id]]
     [:set [:or ::deps.dependency-types/entity-id ::entity-with-id]]]]])

(def ^:private UncheckedEntityId
  "A dependency entity ID as a caller gives it, which [[ensure-entity-id]] checks."
  :metabase.util.malli/value)

(def ^:private DependenciesByType
  "The dependencies of an entity as `{entity-type #{entity-id}}`, with the IDs not yet checked."
  [:map-of ::dependencies.schema/entity-type [:set UncheckedEntityId]])

(def ^:private KeyFn
  "[[key-dependents]] or [[key-dependencies]], called with nodes and the two edge restrictions."
  [:-> [:sequential ::dependencies.schema/node] ::dependencies.schema/edge-restriction ::dependencies.schema/edge-restriction
   ::dependencies.schema/child-map])

(mu/defn- deps-children :- ::dependencies.schema/child-map
  "Get dependency children with optional visibility filtering.

  Returns a map from [src-type src-id] tuples to sets of [dst-type dst-id] tuples representing dependencies.

  `destination-filter` and `source-filter` are filter specs (see `metabase-enterprise.dependencies.db`'s
  `edge-restriction-expr`: nil, `{:visible {...}}`, `{:broken? true}`, `{:types #{...}}`, or
  `{:entity-type ... :ids #{...}}`) restricting the destination (child) and source (parent) side of each edge,
  respectively."
  [{:keys [src-type src-id dst-type dst-id key-seq destination-filter source-filter]}
   :- [:map {:closed true}
       [:src-type           [:enum :from_entity_type :to_entity_type]]
       [:src-id             [:enum :from_entity_id :to_entity_id]]
       [:dst-type           [:enum :from_entity_type :to_entity_type]]
       [:dst-id             [:enum :from_entity_id :to_entity_id]]
       [:key-seq            [:sequential ::dependencies.schema/node]]
       [:destination-filter ::dependencies.schema/edge-restriction]
       [:source-filter      ::dependencies.schema/edge-restriction]]]
  (transduce (map (fn [[entity-type entity-keys]]
                    (let [deps (dependencies.db/dependency-edges
                                {:src-type src-type :src-id src-id :dst-type dst-type :dst-id dst-id
                                 :entity-type entity-type :entity-ids entity-keys
                                 :destination-restriction destination-filter :source-restriction source-filter})]
                      (u/group-by (juxt src-type src-id)
                                  (juxt dst-type dst-id)
                                  conj #{}
                                  deps))))
             merge {}
             (u/group-by first second key-seq)))

(mu/defn- key-dependents :- ::dependencies.schema/child-map
  "Get the dependent entity keys for the entity keys in `key-seq`.

  Entity keys are [entity-type entity-id] tuples. Returns a map from source entity keys
  to sets of dependent (downstream) entity keys.

  `destination-filter` and `source-filter` are filter specs restricting the dependent (child) and queried (parent)
  side of each edge, respectively — see [[deps-children]]."
  ([key-seq :- [:sequential ::dependencies.schema/node]]
   (key-dependents key-seq nil nil))
  ([key-seq            :- [:sequential ::dependencies.schema/node]
    destination-filter :- ::dependencies.schema/edge-restriction
    source-filter      :- ::dependencies.schema/edge-restriction]
   (deps-children
    {:src-type            :to_entity_type
     :src-id              :to_entity_id
     :dst-type            :from_entity_type
     :dst-id              :from_entity_id
     :key-seq             key-seq
     :destination-filter  destination-filter
     :source-filter       source-filter})))

(mu/defn direct-dependents :- ::dependencies.schema/child-map
  "Returns the direct dependents for the given entity key sequence."
  [key-seq :- [:sequential ::dependencies.schema/node]]
  (key-dependents key-seq))

(mu/defn- key-dependencies :- ::dependencies.schema/child-map
  "Get the dependency entity keys for the entity keys in `key-seq`.

  Entity keys are [entity-type entity-id] tuples. Returns a map from source entity keys
  to sets of dependency (upstream) entity keys.

  `destination-filter` and `source-filter` are filter specs restricting the dependency (child) and queried (parent)
  side of each edge, respectively — see [[deps-children]]."
  ([key-seq :- [:sequential ::dependencies.schema/node]]
   (key-dependencies key-seq nil nil))
  ([key-seq            :- [:sequential ::dependencies.schema/node]
    destination-filter :- ::dependencies.schema/edge-restriction
    source-filter      :- ::dependencies.schema/edge-restriction]
   (deps-children
    {:src-type            :from_entity_type
     :src-id              :from_entity_id
     :dst-type            :to_entity_type
     :dst-id              :to_entity_id
     :key-seq             key-seq
     :destination-filter  destination-filter
     :source-filter       source-filter})))

(p/deftype+ DependencyGraph [children-fn]
  graph/Graph
  (children-of [_this key-seq]
    (children-fn (vec key-seq))))

(mu/defn graph-dependents :- ::graph/graph
  "Return a dependency graph for finding dependents (downstream entities)."
  []
  (->DependencyGraph key-dependents))

(mu/defn graph-dependencies :- ::graph/graph
  "Return a dependency graph for finding dependencies (upstream entities)."
  []
  (->DependencyGraph key-dependencies))

(mu/defn- filtered-graph :- ::graph/graph
  "Create a dependency graph with visibility filtering.

  Arguments:
  - `key-fn`: Either key-dependencies or key-dependents, determining graph direction
  - `destination-filter`: Filter spec restricting the child side of a dependency — see [[deps-children]]
  - `source-filter`: Filter spec restricting the parent side of a dependency"
  [key-fn             :- KeyFn
   destination-filter :- ::dependencies.schema/edge-restriction
   source-filter      :- ::dependencies.schema/edge-restriction]
  (->DependencyGraph
   (fn [key-seq]
     (key-fn key-seq destination-filter source-filter))))

(mu/defn filtered-graph-dependencies :- ::graph/graph
  "Create a permission-aware dependency graph for finding upstream dependencies.

  Arguments:
  - `destination-filter`: Filter spec restricting destination entities — see [[deps-children]]
  - `source-filter`: Optional filter spec restricting the parent side of a dependency"
  ([destination-filter :- ::dependencies.schema/edge-restriction]
   (filtered-graph-dependencies destination-filter nil))
  ([destination-filter :- ::dependencies.schema/edge-restriction
    source-filter      :- ::dependencies.schema/edge-restriction]
   (filtered-graph key-dependencies destination-filter source-filter)))

(mu/defn filtered-graph-dependents :- ::graph/graph
  "Create a permission-aware dependency graph for finding downstream dependents.

  Arguments:
  - `destination-filter`: Filter spec restricting destination entities — see [[deps-children]]
  - `source-filter`: Optional filter spec restricting the parent side of a dependency"
  ([destination-filter :- ::dependencies.schema/edge-restriction]
   (filtered-graph-dependents destination-filter nil))
  ([destination-filter :- ::dependencies.schema/edge-restriction
    source-filter      :- ::dependencies.schema/edge-restriction]
   (filtered-graph key-dependents destination-filter source-filter)))

(mu/defn entities->nodes :- [:sequential ::dependencies.schema/node]
  "Converts a map of entities `{entity-type [{:id 1, ...} ...]}` or entity IDs `{entity-type [1]}` into a list of nodes
  `[[entity-type entity-id]]`."
  [entities-map :- EntitiesMap]
  (for [[entity-type entities] entities-map
        entity entities
        :let [id (if (number? entity)
                   entity
                   (:id entity))]
        :when id]
    [entity-type id]))

(mu/defn group-nodes :- ::dependencies.schema/type->ids
  "Groups a list of nodes `[[entity-type entity-id]]` by their type."
  [nodes :- [:sequential ::dependencies.schema/node]]
  (u/group-by first second conj #{} nodes))

(mu/defn transitive-dependents :- ::dependencies.schema/type->ids
  "Given a map of entities `{entity-type [{:id 1, ...} ...]}`, return a map of its transitive dependents
  as `{entity-type #{4 5 6}}` - that is, a map from downstream entity type to a set of IDs.

  Uses the provided `graph`, or defaults to the `:model/Dependency` table in AppDB.

  The inputs must be maps containing `:id`; anything without an `:id` is skipped. They could be Toucan entities,
  `MetadataProvider` entities, user input, etc.

  **Excludes** the input entities from the list of dependents!"
  ([entities-map :- EntitiesMap]
   (transitive-dependents nil entities-map))
  ([graph        :- [:maybe ::graph/graph]
    entities-map :- EntitiesMap]
   (let [graph (or graph (graph-dependents))
         starters (entities->nodes entities-map)]
     (->> (graph/transitive graph starters) ; This returns a flat list.
          group-nodes))))

(mu/defn- ensure-entity-id :- ::deps.dependency-types/entity-id
  "`id`, throwing a 400 when it is not a positive integer."
  [id :- UncheckedEntityId]
  (when-not (pos-int? id)
    (throw (ex-info "Dependency entity id must be a positive integer"
                    {:status-code 400, :id id})))
  id)

(mu/defn- current-dependencies-by-entity :- [:map-of ms/PositiveInt [:set [:tuple ::dependencies.schema/entity-type ms/PositiveInt]]]
  "The dependencies the entities `entity-ids` of type `entity-type` have now, as `[to-entity-type to-entity-id]`, by
  entity id."
  [entity-type :- ::dependencies.schema/entity-type
   entity-ids  :- [:sequential ms/PositiveInt]]
  (update-vals (group-by :from_entity_id (dependencies.db/dependencies-from-entities entity-type entity-ids))
               #(into #{} (map (juxt :to_entity_type :to_entity_id)) %)))

(mu/defn entities-with-new-dependencies :- [:set ms/PositiveInt]
  "The ids of the entities of type `entity-type` among the keys of `id->dependencies`, which have a dependency in the
  `dependencies-by-type` they map to that they don't have yet."
  [entity-type      :- ::dependencies.schema/entity-type
   id->dependencies :- [:map-of ms/PositiveInt DependenciesByType]]
  (let [current (current-dependencies-by-entity entity-type (keys id->dependencies))]
    (into #{}
          (comp (filter (fn [[entity-id dependencies-by-type]]
                          (let [existing (get current entity-id #{})]
                            (some (fn [[to-entity-type ids]]
                                    (some #(not (existing [to-entity-type (ensure-entity-id %)])) ids))
                                  dependencies-by-type))))
                (map key))
          id->dependencies)))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn replace-dependencies-for-entities! :- [:maybe :int]
  "Replace the dependencies of the entities of type `entity-type` with the ones that `id->dependencies` maps their ids
  to, reading, deleting and inserting for all of them together, returning the number inserted, or nil when none are."
  [entity-type      :- ::dependencies.schema/entity-type
   id->dependencies :- [:map-of ms/PositiveInt DependenciesByType]]
  (let [current     (group-by :from_entity_id
                              (dependencies.db/dependencies-from-entities entity-type (keys id->dependencies)))
        to-remove   (for [[entity-id dependencies-by-type] id->dependencies
                          {:keys [id to_entity_type to_entity_id]} (get current entity-id)
                          :when (not (get-in dependencies-by-type [to_entity_type to_entity_id]))]
                      id)
        to-add      (for [[entity-id dependencies-by-type] id->dependencies
                          :let [current-by-type (-> (group-by :to_entity_type (get current entity-id))
                                                    (update-vals #(into #{} (map :to_entity_id) %)))]
                          [to-entity-type ids] dependencies-by-type
                          to-entity-id         (set/difference ids (current-by-type to-entity-type))]
                      {:from_entity_type entity-type
                       :from_entity_id   entity-id
                       :to_entity_type   to-entity-type
                       :to_entity_id     (ensure-entity-id to-entity-id)})]
    (t2/with-transaction [_conn]
      (when (seq to-remove)
        (dependencies.db/delete-dependencies! to-remove))
      (when (seq to-add)
        (dependencies.db/insert-dependencies! to-add)))))

(mu/defn replace-dependencies! :- [:maybe :int]
  "Replace the dependencies of the entity of type `entity-type` with id `entity-id` with the ones specified in
  `dependencies-by-type`, returning the number inserted, or nil when none are."
  [entity-type          :- ::dependencies.schema/entity-type
   entity-id            :- ms/PositiveInt
   dependencies-by-type :- DependenciesByType]
  (replace-dependencies-for-entities! entity-type {entity-id dependencies-by-type}))

(mu/defn delete-dependencies-for-entities!
  "Delete the Dependencies of the entities `entity-type` `entity-ids`, returning the number deleted."
  [entity-type :- ::dependencies.schema/entity-type
   entity-ids  :- [:sequential ms/PositiveInt]]
  (dependencies.db/delete-dependencies-for-entities! entity-type entity-ids))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/Dependency [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/Dependency [_model]
  nil)
