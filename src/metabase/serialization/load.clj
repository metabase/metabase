(ns metabase.serialization.load
  "Import: entities loaded into a store, the app DB by default, a batch at a time, in one transaction."
  (:refer-clojure :exclude [import load])
  (:require
   [clojure.walk :as walk]
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.problems :as serialization.problems]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.serialization.resolve :as resolve]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.serialization.util :as serialization.util]
   [metabase.serialization.writes :as serialization.writes]
   [metabase.util :as u]
   [metabase.util.i18n :as i18n]
   [metabase.util.log :as log])
  (:import
   (java.sql SQLException)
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

(defn- value-paths
  "The path of each place in `x` that holds `v`, but its `:serdes/meta`."
  [x v]
  (cond
    (= x v)         [[]]
    (map? x)        (for [[k child] x
                          :when (not= k :serdes/meta)
                          path  (value-paths child v)]
                      (into [k] path))
    (sequential? x) (for [[i child] (map-indexed vector x)
                          path      (value-paths child v)]
                      (into [i] path))
    :else           []))

(def ^:private not-null-sql-state
  "The SQLSTATE of a not-null constraint violation."
  "23502")

(def ^:private mysql-not-null-error-code
  "MySQL's error code of a NULL in a NOT NULL column, which it reports without [[not-null-sql-state]]."
  1048)

(defn- not-null-column
  "The column that a not-null constraint violation in `chain`, a chain of causes, names, or nil."
  [chain]
  (some (fn [e]
          (when (and (instance? SQLException e)
                     (or (= not-null-sql-state (.getSQLState ^SQLException e))
                         (= mysql-not-null-error-code (.getErrorCode ^SQLException e))))
            (some-> (re-find #"(?i)column [\"'`]([^\"'`]+)[\"'`]" (ex-message e)) second u/lower-case-en keyword)))
        chain))

(defn- error-problems
  "The problems of the [[load-error]] `error` of `entity`, each with the `:target` key of the entity an unresolved
  reference names."
  [error entity]
  (let [chain    (vec (take-while some? (iterate ex-cause (ex-cause error))))
        cause    (first chain)
        column   (u/seek serialization.entity/column-error? chain)
        prefix   (some-> column ex-data :key vector)
        missing  (u/seek resolve/target-not-found? chain)
        schema   (u/seek serialization.entity/schema-error? chain)
        query    (u/seek #(= :serialization/query-schema-error (:type (ex-data %))) chain)
        model    (:model (ex-data error))
        not-null (some-> (not-null-column chain) (as-> k (get-in (serialization.spec/transforms model) [k :as] k)))
        problem  (fn [kind path message] {:kind kind :key_path (serialization.problems/key-path path) :message message})]
    (cond
      missing
      (for [{target-model :model id :id} (resolve/targets missing)
            path (or (seq (value-paths entity id)) [[]])]
        (assoc (problem "unresolved-reference" path (ex-message (resolve/target-not-found target-model id)))
               :target [target-model id]))

      schema
      (or (seq (for [{:keys [key-path message]} (:errors (ex-data schema))]
                 (problem "schema" key-path message)))
          [(problem "schema" [] (ex-message schema))])

      query
      (or (seq (for [{:keys [key-path message]} (:errors (ex-data query))]
                 (problem "invalid-query" (if prefix (into prefix key-path) []) message)))
          [(problem "invalid-query" (or prefix []) (ex-message query))])

      (and not-null (nil? (get entity not-null)))
      [(problem "schema" [not-null] (i18n/tru "is required"))]

      :else
      [(problem "other" (or prefix []) (ex-message cause))])))

(defn load-problems
  "The problems (see [[metabase.serialization.problems]]) of `errors`, the [[load-error]]s of one import, each with the
  `:key` of the entity it is of, the `:model` name and `:entity_id` of that entity, and its key path into the entity
  `entity-of`, a fn of a key, returns for that key. An unresolved reference to an entity that failed too is left out, as
  a consequence of that entity's problems."
  [errors entity-of]
  (let [error-key (fn [error] (let [{:keys [model id]} (ex-data error)] [model id]))
        failed    (into #{} (map error-key) errors)
        problems  (distinct
                   (for [error errors
                         :let  [k      (error-key error)
                                entity (entity-of k)]
                         problem (error-problems error entity)]
                     (assoc problem :key k :model (name (first k)) :entity_id (:entity_id entity))))
        causes    (remove #(failed (:target %)) problems)]
    (mapv #(dissoc % :target) (if (seq causes) causes problems))))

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
