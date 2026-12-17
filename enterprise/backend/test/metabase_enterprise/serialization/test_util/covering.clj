(ns metabase-enterprise.serialization.test-util.covering
  "Values of a Malli schema that make every choice of the schema at least once, in as few values as a greedy search
  finds. A choice is an optional key present or absent, a value of an enum, a branch of a union, a nil where one is
  allowed, or an empty collection. The same schema and rules always give the same values in the same order.

  A collection holds as many of the values of its items as it can, and a map makes one choice for each of its keys, so
  a map has about as many values as its key with the most, the first of which has the largest value of every key. A
  required key without a choice left has its smallest value. A combination that breaks a rule across keys, such as a
  `:fn` in an `:and`, is never made. A choice that no valid value can make is reported by [[dropped]]."
  (:require
   [malli.core :as mc]
   [medley.core :as m]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(def ^:private leaf-values
  "The values of each schema type without children that are not derived from its properties."
  {:any         ["any"]
   :boolean     [false true]
   'boolean?    [false true]
   :double      [1.5]
   :keyword     ["keyword"]
   :nil         [nil]
   :some        ["some"]
   :uuid        ["00000000-0000-4000-8000-000000000001"]
   'nat-int?    [0 1]
   'number?     [1 1.5]
   'pos-int?    [1]
   'some?       ["some"]
   'string?     ["text"]
   'uuid?       ["00000000-0000-4000-8000-000000000001"]})

(def ^:private accept-all (constantly true))

(defn- ref-name
  "The name `schema` refers to its definition by, or nil."
  [schema]
  (case (mc/type schema)
    :ref        (mc/-ref schema)
    ::mc/schema (let [form (mc/form schema)] (when (qualified-keyword? form) form))
    nil))

(defn- note-dropped
  "Records that the choice `value` at the path of `ctx` is in no value."
  [{:keys [dropped path]} value]
  (swap! dropped conj [path value])
  nil)

(defn- pack-greedily
  "`rows` with each of `slot-values`, pairs of a slot and a value, in the first row that `valid?` accepts it in."
  [ctx rows slot-values valid?]
  (reduce (fn [rows [slot value]]
            (let [fits? (fn [row] (and (not (contains? row slot)) (valid? (assoc row slot value))))]
              (if-let [i (first (keep-indexed (fn [i row] (when (fits? row) i)) rows))]
                (assoc-in rows [i slot] value)
                (if (valid? {slot value})
                  (conj rows {slot value})
                  (do (note-dropped (update ctx :path conj slot) value)
                      rows)))))
          rows
          slot-values))

(defn- pack
  "Few rows that hold every value of `slot->values`, pairs of a slot and its values, each row a map from slot to value
  that `valid?` accepts. The row `i` takes the value `i` of each slot, and the values of the rows that are not valid
  go where they fit."
  [ctx slot->values valid?]
  (let [rows             (for [i (range (transduce (map (comp count second)) max 0 slot->values))]
                           (into {} (keep (fn [[slot values]] (when (< i (count values)) [slot (nth values i)]))) slot->values))
        {good true bad false} (group-by (comp boolean valid?) rows)]
    (pack-greedily ctx (vec good) (mapcat seq bad) valid?)))

(defn- validator-of
  "The predicate of the values of `schema`, kept for each form, since compiling one is slow."
  [{:keys [validators validator]} schema]
  (let [form (mc/form schema)]
    (or (get @validators form)
        (get (swap! validators assoc form (validator schema)) form))))

(defmulti ^:private type-cases
  "The values of `schema` in `ctx`, by the type of the schema."
  {:arglists '([ctx schema])}
  (fn [_ctx schema] (mc/type schema)))

(defn- holds-data?
  "Whether `schema` is one of a list, an open map, or any value."
  [schema]
  (case (mc/type schema)
    (:any :sequential :vector :set :tuple :cat :* :+ :map-of) true
    :map (false? (:closed (mc/properties schema)))
    false))

(defn- look-alike-cases
  "The first list and the first map of the `:look-alikes` of `ctx` that `schema` takes."
  [{:keys [look-alikes stack valid? finish] :as ctx} schema]
  (when (holds-data? schema)
    (->> (look-alikes stack)
         (into [] (comp (filter (validator-of ctx schema)) (map finish) (filter valid?)))
         (m/distinct-by map?))))

(defn cases
  "The values of `schema` in `ctx`, without duplicates, that its `:valid?` accepts."
  [ctx schema]
  (let [rule   (get-in ctx [:rules (:entry ctx)])
        ctx    (dissoc ctx :entry)
        values #(concat (type-cases ctx schema) (look-alike-cases ctx schema))]
    (vec (distinct (cond
                     (fn? rule) (filterv (:valid? ctx) (rule ctx values))
                     rule       (filterv (:valid? ctx) rule)
                     :else      (values))))))

(defn- smallest
  "The first of `values` that is not a collection, or the collection that takes the least text."
  [values]
  (first (sort-by #(if (coll? %) (count (pr-str %)) 0) values)))

(defn- largest-first
  "`values` with the collections among them first, by the text they take."
  [values]
  (sort-by (fn [x] (if (coll? x) (- (count (pr-str x))) 0)) values))

(defn- map-cases
  [{:keys [valid? skip?] :as ctx} schema]
  (let [finish   (:finish ctx)
        ctx      (assoc ctx :finish identity)
        entries  (for [[k {:keys [optional]} child] (mc/children schema)
                       :when (and (not= k ::mc/default) (not (skip? (:owner ctx) k)))]
                   [k optional (cases (-> ctx (assoc :valid? accept-all) (update :path conj k) (assoc :entry [(:owner ctx) k]))
                                      child)])
        defaults (into {} (for [[k optional values] entries :when (and (not optional) (seq values))] [k (smallest values)]))
        complete (fn [row] (finish (into {} (remove (comp #{::absent} val)) (merge defaults row))))]
    (if (empty? entries)
      (filterv valid? [{}])
      (mapv complete
            (pack ctx
                  (for [[k optional values] entries] [k (cond-> (vec (largest-first values)) optional (conj ::absent))])
                  (comp valid? complete))))))

(defn- segment-cases
  "The values of `child`, a part of a sequence schema such as `:cat`, as the vectors of items it stands for."
  [ctx child]
  (let [item    (fn [schema] (mapv vector (cases ctx schema)))
        options (mc/children child)]
    (case (mc/type child)
      (:* :+) (let [items (into [] cat (segment-cases ctx (first options)))]
                (cond-> [items] (= :* (mc/type child)) (conj [])))
      :?      (conj (segment-cases ctx (first options)) [])
      :repeat (let [{:keys [min max]} (mc/properties child)
                    items (into [] cat (segment-cases ctx (first options)))
                    n     (clojure.core/max (or min 0) 1)]
                (mapv vec (partition-all (or max (clojure.core/max n (count items)))
                                         (if (< (count items) n) (take n (cycle items)) items))))
      :alt    (into [] (mapcat #(segment-cases ctx %)) options)
      :altn   (into [] (mapcat #(segment-cases ctx (peek %))) options)
      (:cat :catn) (cases ctx child)
      (item child))))

(defn- sequence-cases
  "The values of a schema with one part for each of `parts`, each a vector of vectors of items."
  [{:keys [valid?] :as ctx} parts]
  (let [defaults (into {} (map-indexed (fn [i values] [i (first values)])) parts)
        complete (fn [row] (into [] (mapcat #(get (merge defaults row) %)) (range (count parts))))]
    (if (empty? parts)
      (filterv valid? [[]])
      (when (every? seq parts)
        (mapv complete (pack ctx (map-indexed vector parts) (comp valid? complete)))))))

(defn- collection-cases
  "The collections holding the values of the one child of `schema`, as few as `valid?` allows, and the empty one."
  [{:keys [valid?] :as ctx} schema]
  (let [{:keys [min max]} (mc/properties schema)
        finish  (:finish ctx)
        items   (cases (-> ctx (assoc :valid? accept-all :finish identity) (update :path conj :item))
                       (first (mc/children schema)))
        items   (if (and min (< 0 (count items) min)) (vec (take min (cycle items))) items)
        valid?  (fn [xs] (and (valid? (finish xs)) (<= (count xs) (or max Long/MAX_VALUE))))
        packed  (if (and (seq items) (valid? items))
                  [items]
                  (reduce (fn [colls item]
                            (if-let [i (first (keep-indexed (fn [i coll] (when (valid? (conj coll item)) i)) colls))]
                              (update colls i conj item)
                              (if (valid? [item])
                                (conj colls [item])
                                (do (note-dropped ctx item) colls))))
                          []
                          items))
        packed  (if (and min (< 1 min)) (filterv valid? [items]) packed)]
    (cond-> (mapv finish packed)
      (and (zero? (or min 0)) (valid? [])) (conj []))))

(defn- map-of-cases
  [{:keys [valid?] :as ctx} schema]
  (let [ctx         (assoc ctx :valid? accept-all)
        [ks vs]     (mc/children schema)
        ks          (cases (update ctx :path conj :key) ks)
        vs          (cases (update ctx :path conj :value) vs)
        n           (max (count ks) (count vs))
        unique      (fn [i k] (if (< i (count ks)) k (str k "_" i)))
        entries     (when (and (seq ks) (seq vs))
                      (map (fn [i] [(unique i (nth ks (mod i (count ks)))) (nth vs (mod i (count vs)))]) (range n)))]
    (filterv valid? (cond-> []
                      (seq entries) (conj (into (array-map) entries))
                      true          (conj {})))))

(defn- int-cases [{:keys [min max]}]
  (distinct (remove nil? [(or min 0) (when-not (and max (<= max (or min 0))) (inc (or min 0)))])))

(defn- named-cases
  "The values of the definition of `schema`, which has the name `k`, by the rule of `k` when there is one. The values
  that no constraint from outside narrows are kept for the other places with the same name under the same of the
  `:boundaries`."
  [{:keys [rules stack boundaries cache valid?] :as ctx} schema k]
  (let [rule   (get rules k)
        ctx    (assoc ctx
                      :owner  k
                      :finish (get-in ctx [:finishers k] (:finish ctx))
                      :named  #(cases (update ctx :stack conj k) (mc/schema [:ref %] (mc/options schema))))
        value  (fn [] (cases (update ctx :stack conj k) (mc/deref schema)))
        result (fn []
                 (cond
                   (fn? rule)          (filterv valid? (rule ctx value))
                   rule                (filterv valid? rule)
                   (contains? stack k) []
                   :else               (value)))
        id     [k (into #{} (filter stack) boundaries) (:finish ctx)]]
    (cond
      (not (identical? valid? accept-all)) (result)
      (contains? @cache id)                (get @cache id)
      :else                                (let [values (result)]
                                             (swap! cache assoc id values)
                                             values))))

(defn- constrained
  "`ctx` whose values must also match `schema`."
  [ctx schema]
  (let [outer (:valid? ctx)
        own   (validator-of ctx schema)]
    (assoc ctx :valid? (fn [x] (and (outer x) (own x))))))

(defn- branch-cases
  "The values of each of `branches`, pairs of a key and a schema, that `valid?` accepts as they are."
  [{:keys [valid?] :as ctx} branches]
  (into []
        (mapcat (fn [[k child]]
                  (when-not (= k ::mc/default)
                    (let [ctx    (-> ctx (assoc :valid? accept-all) (update :path conj k))
                          values (cases ctx child)
                          good   (filterv valid? values)]
                      (when (and (seq values) (empty? good))
                        (note-dropped ctx (first values)))
                      good))))
        branches))

(defn- named-values
  "Those of `values`, with keywords as their names, that `valid?` accepts."
  [{:keys [valid?]} values]
  (into [] (comp (map #(if (keyword? %) (subs (str %) 1) %)) (distinct) (filter valid?)) values))

(defmethod type-cases :default [{:keys [valid? candidates] :as ctx} schema]
  (or (some->> (leaf-values (mc/type schema)) (filterv valid?))
      (not-empty (into [] (comp (filter (validator-of ctx schema)) (filter valid?) (take 1)) candidates))
      (note-dropped ctx (list (mc/type schema)))))

(doseq [type [:ref ::mc/schema]]
  (defmethod type-cases type [ctx schema]
    (if-let [k (ref-name schema)]
      (named-cases ctx schema k)
      (cases ctx (mc/deref schema)))))

(doseq [type [:schema :merge :union :select-keys]]
  (defmethod type-cases type [ctx schema] (cases ctx (mc/deref schema))))

(doseq [type [:sequential :vector :set]]
  (defmethod type-cases type [ctx schema] (collection-cases ctx schema)))

(doseq [type [:* :+ :? :repeat :alt :altn]]
  (defmethod type-cases type [{:keys [valid?] :as ctx} schema]
    (filterv valid? (segment-cases (assoc ctx :valid? accept-all) schema))))

(doseq [type [:cat :catn]]
  (defmethod type-cases type [ctx schema]
    (sequence-cases ctx (for [child (mc/children schema)]
                          (segment-cases (assoc ctx :valid? accept-all) (if (vector? child) (peek child) child))))))

(doseq [type [:orn :multi]]
  (defmethod type-cases type [ctx schema]
    (branch-cases ctx (for [[k _ child] (mc/children schema)] [k child]))))

(doseq [type [:enum :=]]
  (defmethod type-cases type [ctx schema] (named-values ctx (mc/children schema))))

(defmethod type-cases :map [ctx schema] (map-cases ctx schema))

(defmethod type-cases :map-of [ctx schema] (map-of-cases ctx schema))

(defmethod type-cases :or [ctx schema] (branch-cases ctx (map-indexed vector (mc/children schema))))

(defmethod type-cases :and [ctx schema]
  (let [ctx (constrained ctx schema)]
    (or (some #(not-empty (cases ctx %)) (mc/children schema)) [])))

(defmethod type-cases :tuple [ctx schema]
  (sequence-cases ctx (for [[i child] (map-indexed vector (mc/children schema))]
                        (mapv vector (cases (-> ctx (assoc :valid? accept-all) (update :path conj i)) child)))))

(defmethod type-cases :maybe [{:keys [valid?] :as ctx} schema]
  (cond-> (vec (cases ctx (first (mc/children schema))))
    (and (:nil? ctx) (valid? nil)) (conj nil)))

(defmethod type-cases :int [{:keys [valid?]} schema] (filterv valid? (int-cases (mc/properties schema))))

(defmethod type-cases :string [{:keys [valid?]} _schema] (filterv valid? ["text"]))

(defn context
  "The context of [[cases]]. `rules` maps the name of a schema, or `[schema-name key]` for a key of a map schema, to
  its values, or to a function of the context and a thunk of the values the schema itself gives. `finishers` maps the
  name of a collection schema to a function of each of its values. `skip?` says of `schema-name` and `key` whether the
  key is left out. `validator` makes the predicate of the values of a schema, [[mc/validator]] by default.
  `candidates` are the values to try for a schema whose values cannot be told from its form, such as a `:re` or a
  `:fn`, the first valid one standing for all. `look-alikes` gives more values for each list, open map and `:any`
  that takes them, from the names of the schemas it is below. `boundaries` are the names of the schemas below which a
  rule gives other values, and `cache`, an atom of a map, shares the values of named schemas between contexts with the
  same other options."
  [{:keys [rules finishers skip? validator nil? candidates look-alikes boundaries cache]}]
  {:rules       (or rules {})
   :finishers   (or finishers {})
   :finish      identity
   :skip?       (or skip? (constantly false))
   :validator   (or validator mr/validator)
   :validators  (atom {})
   :nil?        (boolean nil?)
   :valid?      accept-all
   :stack       #{}
   :candidates  candidates
   :look-alikes (or look-alikes (constantly nil))
   :path        []
   :boundaries  boundaries
   :cache       (or cache (atom {}))
   :dropped     (atom [])})

(defn dropped
  "The `[path value]` of each choice that no value made with `ctx` makes."
  [ctx]
  @(:dropped ctx))
