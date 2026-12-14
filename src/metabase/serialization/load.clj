(ns metabase.serialization.load
  "Import: entities loaded into a store, the app DB by default, a batch at a time, in one transaction."
  (:refer-clojure :exclude [import load])
  (:require
   [clojure.string :as str]
   [clojure.walk :as walk]
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.export :as serialization.export]
   [metabase.serialization.files :as serialization.files]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.serialization.util :as serialization.util]
   [metabase.serialization.writes :as serialization.writes]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log])
  (:import
   (clojure.lang ExceptionInfo)
   (java.time OffsetDateTime ZonedDateTime)))

(set! *warn-on-reflection* true)

(defn before-load
  "The load `items` of `model`, each `{:entity entity :row row :local local}`: the entity, the row it deserializes to,
  and the row of the store it updates, or nil when it is new. Returns the items to load, so a model can leave items
  out, adjust their `:row` against their `:local` row, adjust the `:entity` whose after-insert columns it imports, or
  throw to refuse them, much like a t2 `before-update`, by the `:before-load` of the spec of `model`. By default, the
  items."
  [model items]
  (serialization.spec/before-load model items))

(defn loaded-entities
  "The `entities` of `model` an import loads, before they are checked against the schema of its spec, so that a model
  can leave out the shapes of older exports it no longer loads, by the `:loaded-entities` of the spec of `model`, by
  default all of them."
  [model entities]
  (serialization.spec/loaded-entities model entities))

(defn after-load
  "Runs the side effects of loading `items` of `model`, each a load item (see [[before-load]]) with the loaded
  `:instance`, by the `:after-load` of the spec of `model`. By default, none."
  [model items]
  (serialization.spec/after-load model items))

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

(defn- write!
  "Inserts the `items` with no row of the app DB, without their nil columns, and updates the others with the columns
  of their `:row` that changed, but those their entity loads without to break a cycle, by the write functions of
  `model` (see [[metabase.serialization.writes]]). Returns the items that were loaded, each with its `:instance` and
  whether it was `:written?`, inserted or updated: an item its write function left out is not among them."
  [model items]
  (let [pk       (serialization.spec/primary-key model)
        new-idxs (into [] (keep-indexed (fn [i {:keys [local]}] (when-not local i))) items)
        inserted (when (seq new-idxs)
                   (zipmap new-idxs
                           (serialization.writes/insert-matched!
                            model (mapv #(into {} (filter (comp some? val)) (:row (items %))) new-idxs))))
        updates  (into {}
                       (keep (fn [{:keys [row local entity]}]
                               (when local
                                 (let [changed (changes (apply dissoc row (:serdes/stripped entity)) local)]
                                   (when (seq changed)
                                     [(get local pk) changed])))))
                       items)
        updated  (into #{}
                       (map #(get % pk))
                       (when (seq updates)
                         (serialization.writes/update! model (mapv (fn [[id changed]] (assoc changed pk id)) updates))))]
    (into []
          (comp (map-indexed (fn [i {:keys [row local entity] :as item}]
                               (cond
                                 (not local)
                                 (assoc item :instance (get inserted i) :written? true)

                                 (contains? updated (get local pk))
                                 (assoc item :instance (merge local (apply dissoc row (:serdes/stripped entity))) :written? true)

                                 (not (contains? updates (get local pk)))
                                 (assoc item :instance (merge local (apply dissoc row (:serdes/stripped entity)))))))
                (filter :instance))
          items)))

(defn- prepare-items
  "The load items of `entities` of `model` (see [[before-load]]): deserialized in `store` with `opts`, each with the
  row `locals` holds for it, and passed through [[before-load]]."
  [model store entities opts locals]
  (let [rows (serialization.entity/deserialize-entities model store entities opts)]
    (vec (before-load model (mapv (fn [entity row local] {:entity entity :row row :local local})
                                  entities rows (locals rows))))))

(declare ^:private load-children!)

(defn- load-items!
  "Writes the load `items` of `model`, loads their child entities (see [[metabase.serialization.spec]]), calls the
  `:update!` of `model` with the rows `{pk id}` of the items whose children it inserted, updated or deleted, and
  passes the items to [[after-load]], in `store` with `opts`. Returns the loaded items, each with whether it or a
  child of it was `:written?`."
  [model store items opts]
  (let [pk      (serialization.spec/primary-key model)
        items   (write! model items)
        changed (into #{}
                      (mapcat (fn [[k child-model]] (load-children! child-model store items k opts)))
                      (serialization.spec/children model))]
    (when (seq changed)
      (serialization.writes/update! model (mapv (fn [id] {pk id}) changed)))
    (after-load model items)
    (mapv #(cond-> % (contains? changed (get-in % [:instance pk])) (assoc :written? true)) items)))

(defn- load-children!
  "Loads the entities under `k` in the entities of the loaded parent `items` as rows of `model` that hold their parent's
  primary key, deleting first the children of these parents that none matches on the identity of `model`. A parent
  whose entity lacks `k`, like one loading without the keys that close a dependency cycle, keeps its children. Returns
  the primary keys of the parents whose children it inserted, updated or deleted, at any depth."
  [model store items k opts]
  (let [parent-key (:key (serialization.spec/parent model))
        items      (filter #(contains? (:entity %) k) items)
        parent-pks (into #{} (map (comp :id :instance)) items)
        entities   (vec (for [{:keys [instance entity]} items
                              x                         (get entity k)]
                          (assoc x parent-key (:id instance))))]
    (when (seq parent-pks)
      (let [pk       (serialization.spec/primary-key model)
            existing (protocol/select-by-parent-pks store model parent-pks nil)
            prepared (prepare-items model store entities (assoc opts :nested? true)
                                    #(rows-by-identity model existing %))
            kept     (into #{} (keep #(some-> (:local %) (get pk))) prepared)
            stale    (into [] (remove #(contains? kept (get % pk))) existing)]
        (serialization.writes/delete! model (into #{} (map #(get % pk)) stale))
        (into (into #{} (map #(get % parent-key)) stale)
              (keep #(when (:written? %) (get-in % [:row parent-key])))
              (load-items! model store prepared opts))))))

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
                  (for [[model ks] (group-by first (sort-by str ks))]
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
                           (sort-by (juxt (comp strip-priority first) str)))]
              (when-not k
                (throw (ex-info "Circular dependency that no stripped keys break"
                                {::type :circular-dependency :keys remaining})))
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

(defn- read-each
  "The `[k entity]` of each of the keys `batch`, read by `read-batch` at once, or one key at a time when that fails,
  with `[k nil error]` for a key that fails to read."
  [batch read-batch]
  (try
    (mapv vector batch (read-batch batch))
    (catch Exception _
      (mapv (fn [k]
              (try
                [k (first (read-batch [k]))]
                (catch Exception e
                  [k nil e])))
            batch))))

(defn- entity-id-message
  "The message of the error of `entity`, an entity of `model`, when the import finds entities of `model` by entity id
  and `entity` has no entity id of 21 characters, or nil."
  [model entity]
  (when (= [:entity_id] (serialization.spec/identity-columns model))
    (let [[_ eid] (serialization.entity/key-of entity)
          fix     "give it a unique one of 21 characters, so that the next import updates the entity this one creates"]
      (cond
        (nil? eid)
        (str "The entity has no entity_id: " fix)

        (not (and (string? eid) (= 21 (count eid))))
        (str "The entity_id " (pr-str eid) " is not 21 characters long: " fix)))))

(defn- lint-entity
  "The lint of `entity`, or of an entity that failed to read with `read-error`: `{:type type :error e}` when it breaks
  a rule of [[lint-all]], `{:entity-key key}` with its `[model ref]` key when it breaks none, or nil when the import
  leaves it out."
  [entity read-error]
  (let [model (try (serialization.entity/model-of entity) (catch Exception _ nil))
        error (fn [type message] {:type type :error (ex-info message {})})]
    (cond
      read-error
      {:type :unreadable-entity :error read-error}

      (nil? entity)
      (error :unreadable-entity "The file holds no entity: it is empty or holds only comments")

      (nil? model)
      (error :unreadable-entity (str "The entity names no model: the last item of its serdes/meta needs a model, such as "
                                     "`model: Collection`"))

      (not (serialization.spec/supported-model? model))
      (error :invalid-entity (str "serdes/meta names the model " (name model) ", which serialization does not support"))

      (= :model/Setting model)
      (error :invalid-entity "A Setting belongs in settings.yaml: an import skips a Setting in an entity file")

      :else
      (when-let [loaded (seq (loaded-entities model [entity]))]
        (let [schema-error (try
                             (run! #(serialization.entity/check-import model %) loaded)
                             nil
                             (catch Exception e
                               e))
              id-message   (when-not schema-error
                             (entity-id-message model entity))]
          (cond
            schema-error {:type :invalid-entity :error schema-error}
            id-message   (error :missing-entity-id id-message)
            :else        {:entity-key (serialization.entity/key-of entity)}))))))

(defn lint-all
  "The `{:key k :type type :error e}` of each of the keys `ks` of entity files whose entity fails to read, is empty or
  names no model (`:unreadable-entity`); names a model that serialization does not support, is a Setting, or, among
  the entities an import loads (see [[loaded-entities]]), does not match the schema of its model (`:invalid-entity`);
  is of a model the import finds by entity id and has no `entity_id` of 21 characters (`:missing-entity-id`); or is
  also the entity of other keys, which its error names (`:duplicate-entity`). `read-batch` is a fn of a batch of keys
  that returns their entities; it is called a batch at a time."
  [ks read-batch]
  (let [linted  (into []
                      (comp (partition-all serialization.util/batch-size)
                            (mapcat #(read-each (vec %) read-batch))
                            (keep (fn [[k entity read-error]]
                                    (some-> (lint-entity entity read-error) (assoc :key k)))))
                      ks)
        keys-of (update-vals (group-by :entity-key (filter :entity-key linted)) #(mapv :key %))]
    (into []
          (keep (fn [{k :key, :keys [entity-key] :as lint}]
                  (if-not entity-key
                    lint
                    (when-let [others (seq (remove #{k} (keys-of entity-key)))]
                      {:key   k
                       :type  :duplicate-entity
                       :error (ex-info (str "The entity is also in " (str/join ", " others) ": an import loads only one "
                                            "of them, so keep one file for each entity")
                                       {})}))))
          linted)))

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

;;; ---------------------------------------------------- Normalize -----------------------------------------------------

(defn- error-key
  "The `[model ref]` key of the entity that failed to load with the [[load-error]] `e`."
  [e]
  (let [{:keys [model id]} (ex-data e)]
    [model id]))

(defn- load-all-but-cycles
  "The errors of [[load-all]] of the keys `ks`, read by `read-batch`, with `continue-on-error`. When the dependencies of
  their entities form a cycle that no stripped keys break, which fails the whole import, it loads the other entities,
  with an error for each entity in the cycle or that depends on one."
  [ks read-batch]
  (try
    (load-all ks read-batch :continue-on-error true)
    (catch ExceptionInfo e
      (let [{::keys [type], stuck :keys} (ex-data e)]
        (when-not (= :circular-dependency type)
          (throw e))
        (into (load-all (remove stuck ks) read-batch :continue-on-error true)
              (map (fn [[model id]]
                     (ex-info (str "An import fails on this entity: it is in a dependency cycle that an import cannot "
                                   "break, or depends on an entity that is")
                              {:model model :id id})))
              stuck)))))

(defn- skip-error
  "The error of `entity`, an entity of `model` that has no row after the import."
  [model entity]
  (ex-info (if (empty? (loaded-entities model [entity]))
             (str "The import skips this entity, so there is no file for it: this version of Metabase does not load "
                  "entities of this kind, such as HTTP actions")
             "The import finds no row for this entity once it loads it, so there is no file for it")
           {}))

(defn- export-loaded
  "The `[k entity]` of each of the `[model ref]` keys `ks` of loaded entities that the app DB has a row for: that row,
  read with the columns an export reads, exported. In the order of `ks`, which holds the keys of each model together."
  [ks]
  (into []
        (mapcat (fn [model-ks]
                  (let [model (ffirst model-ks)]
                    (eduction (mapcat (fn [batch]
                                        (let [rows  (protocol/select-by-refs protocol.app-db/store
                                                                             model
                                                                             (into #{} (map second) batch)
                                                                             (serialization.spec/columns model))
                                              found (filterv (comp rows second) batch)]
                                          (map (fn [k entity]
                                                 (if (instance? Exception entity)
                                                   (throw entity)
                                                   [k entity]))
                                               found
                                               (serialization.export/export-batch model (mapv (comp rows second) found))))))
                              (partition-all serialization.util/batch-size model-ks)))))
        (partition-by first ks)))

(defn- exported-files
  "The `{:key k :path path :content content}` of each file an export writes for each `[k entity]` of `exported`, named
  together in their order, as one export names its files."
  [exported]
  (vec (mapcat (fn [[k entity] resolved]
                 (for [[path content] (serialization.files/entity-files resolved entity)]
                   {:key k :path path :content content}))
               exported
               (serialization.files/resolve-storage-paths (serialization.files/file-namer) (mapv second exported)))))

(defn normalize-all
  "The files an export writes for the entities with the `[model ref]` keys `ks` once this instance imports them as
  [[load-all]] does, reading them with `read-batch`, in a transaction it then rolls back. The rollback undoes what the
  import writes to the app DB, but not the primary key values it uses, nor what it schedules or unschedules in Quartz:
  a caller that must leave the Quartz jobs and triggers as they are calls it with no scheduler. The files are named as
  remote sync names them: a model at a time, in the alphabetical order of the models, and by key within a model.

  Returns the `:files`, each `{:key k :path path :content content}`: the YAML file or a resource file of the entity with
  the key `k`, at its path in an export. And the `:errors`, in the order of `ks`: the `{:key k :type
  :unloadable-entity :error e}` of each entity that fails to load, that is in or depends on a dependency cycle that an
  import cannot break, or that the import skips."
  [ks read-batch]
  (protocol/transact
   protocol.app-db/store
   {:rollback-only true}
   (fn []
     (let [load-errors (load-all-but-cycles ks read-batch)
           failed      (into #{} (map error-key) load-errors)
           exported    (export-loaded (sort-by (juxt first str) (remove failed ks)))
           missing     (vec (remove (into failed (map first) exported) ks))
           error-of    (into (zipmap (map error-key load-errors) load-errors)
                             (mapcat (fn [batch]
                                       (map (fn [[model :as k] entity] [k (skip-error model entity)])
                                            batch
                                            (read-batch (vec batch)))))
                             (partition-all serialization.util/batch-size missing))]
       {:files  (exported-files exported)
        :errors (into []
                      (keep (fn [k] (when-let [e (error-of k)] {:key k :type :unloadable-entity :error e})))
                      ks)}))))
