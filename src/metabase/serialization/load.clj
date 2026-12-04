(ns metabase.serialization.load
  "Import: entities loaded into a store, the app DB by default, a batch at a time, in one transaction."
  (:refer-clojure :exclude [import load])
  (:require
   [clojure.walk :as walk]
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.serialization.util :as serialization.util]
   [metabase.serialization.writes :as serialization.writes]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log])
  (:import
   (java.time OffsetDateTime ZonedDateTime)))

(set! *warn-on-reflection* true)

(defn before-load
  "The load `items` of `model`, each `{:entity entity :row row :local local}`: the entity, the row it deserializes to,
  and the row of the store it updates, or nil when it is new. Returns the items to load, so a model can leave items
  out, adjust their `:row` against their `:local` row, adjust the `:entity` whose after-insert columns it imports, or
  throw to refuse them, much like a t2 `before-update`, by the `:before-load` of the spec of `model`. By default, the
  items."
  [model items]
  (if-let [f (:before-load (serialization.spec/spec model))]
    (f items)
    items))

(defn loaded-entities
  "The `entities` of `model` an import loads, before they are checked against the schema of its spec, so that a model
  can leave out the shapes of older exports it no longer loads, by the `:loaded-entities` of the spec of `model`, by
  default all of them."
  [model entities]
  (if-let [f (:loaded-entities (serialization.spec/spec model))]
    (f entities)
    entities))

(defn after-load
  "Runs the side effects of loading `items` of `model`, each a load item (see [[before-load]]) with the loaded
  `:instance`, by the `:after-load` of the spec of `model`. By default, none."
  [model items]
  (when-let [f (:after-load (serialization.spec/spec model))]
    (f items)))

(def ^:private import-opts
  "The options of an import into the app DB, which creates the Users, Databases, Tables and Fields it lacks."
  {:create-missing? true})

(defn- rows-by-refs
  "The row of `model` in `store` each of `entities` updates, found by its ref, or nil."
  [store model entities]
  (let [refs  (mapv #(serialization.entity/entity-ref model %) entities)
        found (protocol/select-by-refs store model (into #{} (remove nil?) refs) nil)]
    (mapv #(get found %) refs)))

(defn- rows-by-identity
  "The row among `rows`, the rows of the store a child entity can update, each of `deserialized` matches on the
  identity columns of `model`, or nil; of several matches the oldest wins."
  [model rows deserialized]
  (let [[k :as ks] (serialization.spec/identity-columns model)
        tuple      (apply juxt ks)
        pk         (serialization.spec/primary-key model)
        by-tuple   (serialization.util/index-first (sort-by #(get % pk) rows) tuple identity)]
    (mapv #(when (some? (get % k)) (get by-tuple (tuple %))) deserialized)))

(defn- comparable
  "`x` as an import compares it with a value of the store: without the uuids and metadata providers of MBQL clauses,
  which every import of a query regenerates, with temporals as instants, localized strings as their text, and byte
  arrays as their bytes."
  [x]
  (walk/postwalk (fn [y]
                   (cond
                     (i18n/localized-string? y)     (str y)
                     (bytes? y)                     (vec y)
                     (map? y)                       (dissoc y :lib/uuid :lib/metadata)
                     (instance? OffsetDateTime y)   (.toInstant ^OffsetDateTime y)
                     (instance? ZonedDateTime y)    (.toInstant ^ZonedDateTime y)
                     :else                          y))
                 x))

(defn- same?
  "Whether `x`, an imported value, equals `local`, the value of the row of the store it updates."
  [x local]
  (or (= x local) (= (comparable x) (comparable local))))

(defn- changes
  "The columns of `row` whose values differ from those of `local`, the row it updates, a column `local` lacks counting
  as nil."
  [row local]
  (into {} (remove (fn [[k v]] (same? v (get local k)))) row))

(defn- kept-row
  "`row`, an imported row that updates `local`, with the value of `local` in each column whose imported value it
  matches."
  [row local]
  (into {} (map (fn [[k v]] [k (let [stored (get local k)] (if (same? v stored) stored v))])) row))

(defn- without-nils
  "`row` without its nil columns."
  [row]
  (into {} (filter (comp some? val)) row))

(defn- prepare-items
  "The load items of `entities` of `model` (see [[before-load]]): deserialized in `store` with `opts`, each with the
  row `locals` holds for it, and passed through [[before-load]]."
  [model store entities opts locals]
  (let [rows (serialization.entity/deserialize-entities model store entities opts)]
    (vec (before-load model (mapv (fn [entity row local] {:entity entity :row row :local local})
                                  entities rows (locals rows))))))

(declare ^:private prepare-children)

(defn- tree-entity-ids
  "The map from each model of the trees of `entities` of `model`, the model and its child models whose rows load with
  their parent, to the set of the entity ids of its entities in them, for the models whose identity is the entity id."
  [model entities]
  (let [own (when (= [:entity_id] (serialization.spec/identity-columns model))
              {model (into #{} (keep :entity_id) entities)})]
    (reduce (fn [acc [k child-model]]
              (if (serialization.spec/top-level? child-model)
                acc
                (merge-with into acc (tree-entity-ids child-model (into [] (mapcat k) entities)))))
            own
            (serialization.spec/children model))))

(defn- pending-store
  "`store` that resolves a ref of `pending`, a map from model to the refs of the rows of a write, to the ref itself when
  it holds no row for it, so that a child row can name its new parent or a new sibling that the parent's write
  functions create, which resolve it."
  [store pending]
  (reify protocol/Store
    (select-by-pks [_ model pks columns]
      (protocol/select-by-pks store model pks columns))
    (select-by-refs [_ model refs columns]
      (let [found (protocol/select-by-refs store model refs columns)
            pk    (serialization.spec/primary-key model)]
        (into found
              (keep #(when (and (not (contains? found %)) (contains? (get pending model) %)) [% {pk %}]))
              refs)))
    (select-by-parent-pks [_ model parent-pks columns]
      (protocol/select-by-parent-pks store model parent-pks columns))
    (transact [_ opts f]
      (protocol/transact store opts f))))

(defn- child-locals
  "The stored row each of `rows`, child rows of `model` whose parent is at the same index of `owners`, matches on the
  identity of `model` among the stored children of its own parent in `by-owner`, or nil."
  [model rows owners by-owner]
  (let [matched (into {}
                      (mapcat (fn [[owner idxs]]
                                (map vector idxs (rows-by-identity model (get by-owner owner) (mapv rows idxs)))))
                      (group-by owners (range (count rows))))]
    (mapv matched (range (count rows)))))

(defn- prepare-child-items
  "`items`, load items of `parent-model`, with the load items of the children of `model` their entities hold under `k`
  at `[::children k]` of each item that holds `k`, each matched on the identity of `model` to a stored child of its
  parent, with their own children prepared the same way, and `::removed?` on an item a stored child of which none
  matches."
  [parent-model model k store items opts]
  (let [parent-pk  (serialization.spec/primary-key parent-model)
        pk         (serialization.spec/primary-key model)
        parent-key (:key (serialization.spec/parent model))
        local-pk   (fn [i] (some-> (:local (nth items i)) (get parent-pk)))
        holders    (into [] (keep-indexed (fn [i item] (when (contains? (:entity item) k) i))) items)
        local-pks  (into #{} (keep local-pk) holders)
        existing   (if (seq local-pks) (protocol/select-by-parent-pks store model local-pks nil) [])
        by-parent  (group-by #(get % parent-key) existing)
        pairs      (vec (for [i holders, x (get-in items [i :entity k])]
                          [i (cond-> x (local-pk i) (assoc parent-key (local-pk i)))]))
        owners     (mapv first pairs)
        entities   (mapv second pairs)
        rows       (vec (serialization.entity/deserialize-entities model (::store opts store) entities
                                                                   (assoc opts :nested? true)))
        locals     (child-locals model rows owners (into {} (map (fn [i] [i (get by-parent (local-pk i))])) holders))
        prepared   (prepare-children model store
                                     (vec (before-load model (mapv (fn [owner entity row local]
                                                                     {:entity entity :row row :local local ::owner owner})
                                                                   owners entities rows locals)))
                                     opts)
        kept       (into #{} (keep #(some-> (:local %) (get pk))) prepared)
        removed    (into #{} (comp (remove #(contains? kept (get % pk))) (map #(get % parent-key))) existing)
        by-owner   (group-by ::owner prepared)]
    (reduce (fn [items i]
              (cond-> (assoc-in items [i ::children k] (vec (get by-owner i)))
                (contains? removed (local-pk i)) (assoc-in [i ::removed?] true)))
            items
            holders)))

(defn- prepare-children
  "`items`, load items of `model`, with the children their entities hold prepared (see [[prepare-child-items]]), but
  those of a child model that is top-level, which load as rows of their own."
  [model store items opts]
  (reduce (fn [items [k child-model]]
            (if (serialization.spec/top-level? child-model)
              items
              (prepare-child-items model child-model k store items opts)))
          items
          (serialization.spec/children model)))

(defn- prepare-trees
  "`items`, load items of the top-level `model`, with their children prepared (see [[prepare-children]]), whose
  references to a parent or sibling that the write of their trees creates resolve to its entity id."
  [model store items opts]
  (let [pending (tree-entity-ids model (mapv :entity items))]
    (prepare-children model store items (assoc opts ::store (pending-store store pending)))))

(defn- tree-changed?
  "Whether the children of `item`, a load item of `model` with its children prepared, changed: one of them is new, is
  gone, or changed a column, at any depth."
  [model item]
  (boolean
   (or (::removed? item)
       (some (fn [[k child-model]]
               (some #(or (nil? (:local %))
                          (seq (changes (:row %) (:local %)))
                          (tree-changed? child-model %))
                     (get-in item [::children k])))
             (serialization.spec/children model)))))

(declare ^:private part-rows)

(defn- part-row
  "The row that the load item `item` of `model`, a child model, is written as by its parent (see
  [[metabase.serialization.spec]]): the columns of its row but its parent's key, with its primary key and its stored
  values for the columns the import leaves unchanged when it updates a stored child, without its nil columns when it
  is new, and its own children."
  [model {:keys [row local] :as item}]
  (let [row (dissoc row (:key (serialization.spec/parent model)))]
    (merge (if local
             (assoc (kept-row row local) (serialization.spec/primary-key model) (get local (serialization.spec/primary-key model)))
             (without-nils row))
           (part-rows model item))))

(defn- part-rows
  "The map from each key of children that the entity of `item`, a load item of `model`, holds to the rows of its
  children of that key (see [[part-row]])."
  [model item]
  (into {}
        (keep (fn [[k child-model]]
                (when-let [children (get-in item [::children k])]
                  [k (mapv #(part-row child-model %) children)])))
        (serialization.spec/children model)))

(defn- write!
  "Updates the `items` with a row of the app DB whose columns or children changed, with the columns of their `:row`
  that changed, but those their entity loads without to break a cycle, and their children, then inserts the others,
  without their nil columns, with their children, by the write functions of `model` (see
  [[metabase.serialization.writes]]). Returns the items that were loaded, each with its `:instance`: an item its
  write function left out is not among them."
  [model items]
  (let [pk       (serialization.spec/primary-key model)
        updates  (into {}
                       (keep (fn [{:keys [row local entity] :as item}]
                               (when local
                                 (let [changed (changes (apply dissoc row (:serdes/stripped entity)) local)]
                                   (when (or (seq changed) (tree-changed? model item))
                                     [(get local pk) (merge changed (part-rows model item))])))))
                       items)
        updated  (into #{}
                       (map #(get % pk))
                       (when (seq updates)
                         (serialization.writes/update! model (mapv (fn [[id changed]] (assoc changed pk id)) updates))))
        new-idxs (into [] (keep-indexed (fn [i {:keys [local]}] (when-not local i))) items)
        inserted (when (seq new-idxs)
                   (zipmap new-idxs
                           (serialization.writes/insert-matched!
                            model (mapv #(merge (without-nils (:row (items %))) (part-rows model (items %))) new-idxs))))]
    (into []
          (comp (map-indexed (fn [i {:keys [row local entity] :as item}]
                               (cond
                                 (not local)
                                 (assoc item :instance (get inserted i))

                                 (or (contains? updated (get local pk)) (not (contains? updates (get local pk))))
                                 (assoc item :instance (merge local (apply dissoc row (:serdes/stripped entity)))))))
                (filter :instance))
          items)))

(declare ^:private load-items!)

(defn- load-nested-rows!
  "Loads the entities under `k` in the entities of the loaded `items` of `parent-model` as rows of `model`, a top-level
  child model whose rows only older exports nest, holding their parent's primary key, through the write functions of
  `model`, deleting first the rows of these parents that none matches on the identity of `model`. A parent whose entity
  lacks `k` keeps its rows."
  [parent-model model store items k opts]
  (let [parent-pk  (serialization.spec/primary-key parent-model)
        parent-key (:key (serialization.spec/parent model))
        items      (filter #(contains? (:entity %) k) items)
        parent-pks (into #{} (map (comp #(get % parent-pk) :instance)) items)
        entities   (vec (for [{:keys [instance entity]} items
                              x                         (get entity k)]
                          (assoc x parent-key (get instance parent-pk))))]
    (when (seq parent-pks)
      (let [pk       (serialization.spec/primary-key model)
            existing (protocol/select-by-parent-pks store model parent-pks nil)
            prepared (prepare-items model store entities (assoc opts :nested? true)
                                    #(rows-by-identity model existing %))
            kept     (into #{} (keep #(some-> (:local %) (get pk))) prepared)
            stale    (into [] (remove #(contains? kept (get % pk))) existing)]
        (serialization.writes/delete! model (into #{} (map #(get % pk)) stale))
        (load-items! model store prepared opts)))))

(defn- load-items!
  "Writes the load `items` of `model`, a top-level model, with the children their entities hold, by the write functions
  of `model`, loads the rows of the top-level child models that older exports nest in them, and passes the items to
  [[after-load]], in `store` with `opts`. Returns the loaded items."
  [model store items opts]
  (let [items (write! model (prepare-trees model store items opts))]
    (doseq [[k child-model] (serialization.spec/children model)
            :when (serialization.spec/top-level? child-model)]
      (load-nested-rows! model child-model store items k opts))
    (after-load model items)
    items))

(defn load
  "Loads `entities` of `model` into `store`, the app DB by default, with `opts`, creating the rows they refer to by
  default, in one batch: each updates the row of the store its ref finds, or is inserted. Returns the loaded
  instances."
  ([model entities]
   (load model protocol.app-db/store entities import-opts))
  ([model store entities opts]
   (let [entities (vec (loaded-entities model entities))]
     (mapv :instance
           (load-items! model store (prepare-items model store entities opts (fn [_] (rows-by-refs store model entities)))
                        opts)))))

(defn import
  "The rows that `entities` of `model` import to, with their references resolved at once in the app DB."
  [model entities]
  (serialization.entity/deserialize-entities model protocol.app-db/store (vec entities) import-opts))

(defn local-rows
  "The row of the app DB each of `entities` of `model` updates, found by its ref without creating anything, or nil."
  [model entities]
  (rows-by-refs protocol.app-db/store model (vec entities)))

;;; ------------------------------------------------------ Order -------------------------------------------------------

(def ^:private circular-keys
  "The keys that break the dependency cycles a model can be part of: an entity in a cycle loads without them first,
  then again whole. A dashboard question's card points at its dashboard, whose dashcards point at the card."
  {:model/Dashboard #{:dashcards :parameters}
   :model/Document  #{:document}
   :model/Card      #{:dashboard_id :document_id :parameters}})

(def ^:private strip-priority
  "The models whose entities break a cycle first: the keys a card loads without matter least."
  {:model/Card 0 :model/Document 1 :model/Dashboard 2})

(defn- batch-references
  "The `[k {:all keys :stripped keys :children keys}]` of each `[k entity]` of `batch`, entities with their keys: the
  keys of the entities it and its child entities depend on, whole and without the keys that close its dependency
  cycles, and the keys of its child entities."
  [batch]
  (for [[model pairs] (group-by ffirst batch)
        :let [ks       (mapv first pairs)
              entities (mapv second pairs)
              strip    (circular-keys model)
              all      (serialization.dependencies/import-dependencies-with-children model entities)
              stripped (when strip
                         (serialization.dependencies/import-dependencies-with-children
                          model (mapv #(apply dissoc % strip) entities)))]
        [i k] (map-indexed vector ks)]
    [k {:all      (cond-> (nth all i) (not strip) (disj k))
        :stripped (when strip (disj (nth stripped i) k))
        :children (serialization.dependencies/child-keys model (nth entities i))}]))

(defn- prerequisites
  "The map from each of `ks`, the `[model ref]` keys of entities, to `{:all keys :stripped keys}`: the keys among them
  of the entities that the entity `read-batch` returns for it, and its child entities, refer to, whole and without the
  keys that close its dependency cycles. A reference to a child entity is to its parent. `read-batch` is a fn of a
  batch of keys, returning their entities, and only the references of the entities stay in memory."
  [ks read-batch]
  (let [refs    (into {}
                      (comp (partition-all serialization.util/batch-size)
                            (mapcat (fn [batch] (batch-references (map vector batch (read-batch (vec batch)))))))
                      ks)
        parents (into {} (for [[k {:keys [children]}] refs, child-key children] [child-key k]))
        among   (fn [ks-refs] (into #{} (comp (map #(get parents % %)) (filter refs)) ks-refs))]
    (update-vals refs (fn [{:keys [all stripped]}]
                        {:all      (among all)
                         :stripped (some-> stripped among)}))))

(defn load-order
  "The keys `ks` of the entities `read-batch` returns for a batch of them, `[model ref]`, as batches to load in order,
  each `{:model model :keys [...] :strip keys}`: every entity after the entities among them it refers to. A dependency
  cycle is broken by one of its entities, which comes first in a batch without the `:strip` keys that close the cycle,
  and again later whole."
  [ks read-batch]
  (let [prereqs (prerequisites ks read-batch)
        batches (fn [ks strip]
                  (for [[model ks] (group-by first (sort-by pr-str ks))]
                    {:model model :keys (vec ks) :strip strip}))]
    (loop [remaining (set ks) loaded #{} stripped #{} order []]
      (if (empty? remaining)
        order
        (let [ready (filter #(every? loaded (:all (prereqs %))) remaining)]
          (if (seq ready)
            (recur (reduce disj remaining ready) (into loaded ready) stripped (into order (batches ready nil)))
            (let [[k] (->> remaining
                           (filter #(when-let [deps (and (not (stripped %)) (:stripped (prereqs %)))]
                                      (every? (some-fn loaded stripped) deps)))
                           (sort-by (juxt (comp strip-priority first) pr-str)))]
              (when-not k
                (throw (ex-info "Circular dependency that no stripped keys break" {:keys remaining})))
              (recur remaining (conj loaded k) (conj stripped k)
                     (into order (batches [k] (circular-keys (first k))))))))))))

;;; --------------------------------------------------- Transaction ----------------------------------------------------

(defn load-error
  "The error of `entity`, an entity of `model`, failing to load with `e`. Its ex-data names the entity by
  `:model`, `:id`, its ref, and `:name`, with the `:stripped` keys it loaded without, if any."
  [model entity e]
  (let [[_ id] (serialization.entity/key-of entity)]
    (ex-info (format "Failed to load %s" (serialization.entity/log-str entity))
             (cond-> {::type :load-error :model model :id id :name (when (string? (:name entity)) (:name entity))}
               (:serdes/stripped entity) (assoc :stripped (:serdes/stripped entity)))
             e)))

(defn load-error?
  "Whether `e` is a [[load-error]]."
  [e]
  (= :load-error (::type (ex-data e))))

(defn- load-batch!
  "Loads `entities` of `model` in a savepoint; when they fail, rolls back to it and loads them one at a time, each in
  its own savepoint, to tell the [[load-error]] of each entity that fails. Throws the first of them unless
  `continue-on-error`, and returns them otherwise."
  [model store entities opts continue-on-error]
  (let [load (fn [entities]
               (protocol/transact store {} #(load model store entities opts)))]
    (try
      (load entities)
      []
      (catch Exception e
        (let [errors (into []
                           (keep (fn [entity]
                                   (try
                                     (load [entity])
                                     nil
                                     (catch Exception e
                                       (load-error model entity e)))))
                           entities)]
          (when-not continue-on-error
            (throw (or (first errors) e)))
          (doseq [error errors]
            (log/warnf "Skipping %s: %s" (ex-message error) (ex-message (ex-cause error))))
          errors)))))

(defn do-with-import-transaction
  "Calls `thunk`, which should do the whole import, in one transaction of the app DB (see [[with-import-transaction]]),
  marking the dependents of what it changes once at its end, and retrying it on a transient DB error."
  [thunk]
  (protocol/transact protocol.app-db/store {:retries 3} thunk))

(defmacro with-import-transaction
  "Runs `body`, which should do the whole import, in one transaction of the app DB, so it lands whole or not at all."
  [& body]
  `(do-with-import-transaction (fn [] ~@body)))

(defn load-all
  "Loads the entities with the `[model ref]` keys `ks` into the app DB in one transaction, every entity after what it
  depends on. `read-batch` is a fn of a batch of keys returning their entities, called a batch at a
  time so that the whole import need not fit in memory. Retries the whole import on a transient DB error. With
  `continue-on-error`, an entity that fails to load is left out and its error returned; otherwise the first failure
  rolls the whole import back. With `skip-schema-validation`, entities are only normalized, not checked against their spec
  schema, and queries load even when this instance's query schema rejects them. With `store`, it loads into that store rather than the app DB. Returns the errors."
  [ks read-batch & {:keys [continue-on-error skip-schema-validation store] :or {store protocol.app-db/store}}]
  (let [order (load-order ks read-batch)
        opts  {:create-missing?         true
               :skip-schema-validation? (boolean skip-schema-validation)}]
    (protocol/transact
     store
     {:retries 3}
     (fn []
       (into []
             (mapcat (fn [{:keys [model keys strip]}]
                       (eduction (comp (partition-all serialization.util/batch-size)
                                       (mapcat (fn [batch]
                                                 (load-batch! model
                                                              store
                                                              (mapv #(cond-> %
                                                                       strip (-> (as-> e (apply dissoc e strip))
                                                                                 (assoc :serdes/stripped strip)))
                                                                    (read-batch (vec batch)))
                                                              opts
                                                              continue-on-error))))
                                 keys)))
             order)))))
