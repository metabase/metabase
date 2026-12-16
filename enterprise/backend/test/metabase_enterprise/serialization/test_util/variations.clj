(ns metabase-enterprise.serialization.test-util.variations
  "Variations of valid entities with every place an entity can hold a value changed: [[malformed]] ones that their
  schemas reject, [[dangling]] ones that refer to entities no file has, and [[denormalized]] ones that normalization
  changes.

  A place is a key below the nearest key or MBQL clause around it, like the `:alias` of `:joins` or the first argument
  of `starts-with`, wherever it is. As many changes as can be told apart go to one entity."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase-enterprise.serialization.test-util.rules :as rules]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(defn- clause?
  "Whether `x` is a list that starts with a name, like an MBQL clause, rather than a list of items."
  [x]
  (and (sequential? x) (string? (first x)) (next x)))

(defn- place-name
  "The name of `k`, a key or an index of `x`, for the places that stand for each other."
  [x k]
  (cond
    (clause? x)     (str (first x) "/" k)
    (sequential? x) "item"
    :else           (let [k (u/qualified-name k)]
                      (if (or (str/starts-with? k "[") (str/starts-with? k "{"))
                        "column"
                        (str/replace k #"_\d+$" "")))))

(defn- places-below
  [whole? x path parent]
  (when (coll? x)
    (for [[k v] (if (map? x) x (map-indexed vector x))
          :when (not= [:serdes/meta] (conj path k))
          :let  [self (place-name x k)
                 path (conj path k)]
          place (cons {:path path, :place [parent self], :value v}
                      (when-not (whole? v)
                        (places-below whole? v path (if (= self "item") parent self))))]
      place)))

(defn- places
  "The `{:path path :place place :value value}` of everything in `entity`, an entity of `model`, but the parts of the
  values that are `whole?`."
  [model entity whole?]
  (places-below whole? entity [] (name model)))

(defn- update-at
  "`x` with `f` applied to what is at `path`."
  [x [k & ks] f]
  (let [x (cond-> x (and (sequential? x) (not (vector? x))) vec)]
    (assoc x k (if ks (update-at (get x k) ks f) (f (get x k))))))

(defn- change
  "`x` with the value at `path` changed as the change says: to its `:put`, or removed with `:remove?`."
  [x path {:keys [put remove?]}]
  (if-not remove?
    (update-at x path (constantly put))
    (if-let [parent (not-empty (pop path))]
      (update-at x parent #(dissoc % (peek path)))
      (dissoc x (peek path)))))

(defn- item-list
  "The path of the innermost list of maps or clauses around `path` in `x`, or nil."
  [x path]
  (last (for [n     (range 1 (count path))
              :let  [list-path (subvec path 0 n)
                     xs        (get-in x list-path)]
              :when (and (sequential? xs) (not (clause? xs)) (coll? (first xs)))]
          list-path)))

(defn- prefix? [a b]
  (and (<= (count a) (count b)) (= a (subvec b 0 (count a)))))

(defn- compatible
  "As many of `changes` as can be made at once, at most `limit` and in order: those in items of the same `:list`, or in
  places of which none holds the other."
  [limit changes]
  (loop [made [], regions #{}, [{:keys [path] own :list :as change} & more] changes]
    (if (or (nil? change) (= limit (count made)))
      made
      (let [region (or own path)]
        (if (or (and own (contains? regions [region own]))
                (not-any? (fn [[other]] (or (prefix? other region) (prefix? region other))) regions))
          (recur (conj made change) (conj regions [region own]) more)
          (recur made regions more))))))

(defn- change-items
  "`[entity changes]`: `entity` whose list at `list-path` holds its first item, which the rest of the entity can refer
  to, and a copy of an item for each of `changes`, changed when `change?`, and the changes with the path each is `:at`."
  [entity list-path changes change?]
  (let [items (get-in entity list-path)
        below #(subvec (:path %) (inc (count list-path)))
        item  (fn [{:keys [path] :as item-change}]
                (let [item (nth items (nth path (count list-path)))]
                  (cond
                    (not change?)              item
                    (seq (below item-change))  (change item (below item-change) item-change)
                    :else                      (:put item-change))))]
    [(update-at entity list-path (constantly (into [(first items)] (map item) changes)))
     (map-indexed (fn [i item-change] (assoc item-change :at (into (conj list-path (inc i)) (below item-change)))) changes)]))

(defn- change-all
  "`[entity changes]`: `entity` with each of `changes`, [[compatible]] ones, made when `change?`, and the changes with
  the path each is `:at`."
  [entity changes change?]
  (let [by-list (group-by :list changes)
        direct  (get by-list nil)]
    (reduce-kv (fn [[x made] list-path in-list]
                 (let [[x in-list] (change-items x list-path in-list change?)]
                   [x (into made in-list)]))
               [(if change? (reduce (fn [x c] (change x (:path c) c)) entity direct) entity)
                (mapv #(assoc % :at (:path %)) direct)]
               (dissoc by-list nil))))

(def ^:private decoder+explainer
  (memoize (fn [model]
             (let [schema (serialization.spec/schema model)]
               [(mc/decoder schema (mtx/transformer mtx/default-value-transformer {:name :normalize} {:name :legacy-int-field-ids}))
                (mr/explainer schema)]))))

(defn- comparable-path
  "`path` with the names of keys in kebab case, as normalization may rename them."
  [path]
  (mapv #(cond-> % (or (keyword? %) (string? %)) (-> u/qualified-name u/->kebab-case-en)) path))

(defn- errors
  "The `[path schema-path]` of each error of `entity`, an entity of `model`, with the names of keys in kebab case."
  [model entity]
  (let [[decode explain] (decoder+explainer model)]
    (into #{}
          (map (fn [{:keys [in path]}] [(comparable-path in) path]))
          (:errors (try
                     (explain (decode (serialization.entity/external-entity model entity)))
                     (catch Exception _ {:errors [{:in [], :path [::thrown]}]}))))))

(defn- reported
  "Those of `changes` that the schema of `model` reports when all are made in `entity`: an error is at or in the changed
  place, or it is around that place and the change gives it alone."
  [model entity changes]
  (let [[changed made] (change-all entity changes true)
        known          (errors model (first (change-all entity changes false)))
        found          (into #{} (comp (remove known) (map first)) (errors model changed))]
    (filterv (fn [{:keys [at] :as change}]
               (let [path (comparable-path at)]
                 (or (some (partial prefix? path) found)
                     (and (some #(prefix? % path) found)
                          (or (= 1 (count made))
                              (seq (reported model entity [(dissoc change :at)])))))))
             made)))

(defn- solve
  "The lists of the changes of `candidates`, each a list of alternatives, that `accepted` returns when they are made
  together. A list of which it returns none is halved, down to one change, which then gives way to its next
  alternative."
  [candidates accepted]
  (loop [candidates candidates, limit (count candidates), solved []]
    (if (empty? candidates)
      solved
      (let [batch (compatible limit (map first candidates))
            ok    (accepted batch)
            done  (into #{} (map :id) ok)]
        (cond
          (seq ok)     (recur (remove (comp done :id first) candidates) (* 2 limit) (conj solved (mapv #(dissoc % :at) ok)))
          (next batch) (recur candidates (quot (count batch) 2) solved)
          :else        (recur (concat (rest candidates) (some-> (next (first candidates)) vec list)) 2 solved))))))

(def ^:private max-changes
  "The most changes to make in one entity, which keeps what the lint reports about it readable."
  20)

(defn- pack
  "The lists of changes of `solved` in as few lists of at most [[max-changes]] as a greedy search finds, each still
  `accepted` as a whole."
  [solved accepted]
  (reduce (fn [packed changes]
            (or (first (keep-indexed (fn [i others]
                                       (let [together (compatible Long/MAX_VALUE (into others changes))]
                                         (when (and (<= (count together) max-changes)
                                                    (= (count together) (+ (count others) (count changes)))
                                                    (= (count together) (count (accepted together))))
                                           (assoc packed i together))))
                                     packed))
                (conj packed (vec changes))))
          []
          (sort-by (comp - count) (mapcat (partial partition-all max-changes) solved))))

(defn- shrunk
  "`x` without the keys, and with only the first of the items, that are not at or around one of `paths` and that `same?`
  holds without."
  ([x paths same?]
   (shrunk x [] paths same?))
  ([x path paths same?]
   (let [value   (if (seq path) (get-in x path) x)
         around? (fn [path] (some (partial prefix? path) paths))
         below   (fn [x k]
                   (let [path (conj path k)]
                     (if (some #(prefix? % path) paths)
                       x
                       (shrunk x path paths same?))))]
     (cond
       (map? value)
       (reduce (fn [x k]
                 (let [smaller (change x (conj path k) {:remove? true})]
                   (if (and (not (around? (conj path k))) (not= [:serdes/meta] (conj path k)) (same? smaller))
                     smaller
                     (below x k))))
               x
               (keys value))

       (and (sequential? value) (seq path))
       (let [smaller (when (and (next value) (not (clause? value)) (not (around? path)))
                       (change x path {:put [(first value)]}))]
         (if (and smaller (same? smaller))
           (below smaller 0)
           (reduce below x (range (count value)))))

       :else x))))

(defn- unseen-changes
  "The `alternatives-of` each place of `entity`, lists of alternatives by their kind, with the `:id`s that the volatile
  set `seen` does not hold yet, which it adds to it."
  [seen model entity alternatives-of]
  (into []
        (for [{:keys [place] :as at}  (places model entity (constantly false))
              [kind alternatives]     (alternatives-of at)
              :let                    [id [place kind]]
              :when                   (and (seq alternatives) (not (contains? @seen id)))]
          (do (vswap! seen conj id)
              (mapv #(merge (select-keys at [:path :place]) {:id id} %) alternatives)))))

(defn- vary
  "The `{:model model :entity entity :changes changes}` that make the changes `alternatives-of` gives for each place of
  the entities of `model->entities`. `accepted-of` is a fn of the model and the entity, returning the fn that [[solve]]
  takes, and `same-of` one of the model, returning what stays the same when the entity gets smaller."
  [model->entities alternatives-of accepted-of same-of]
  (let [seen  (volatile! #{})
        cases (vec (for [[model entities] model->entities
                         entity           entities]
                     [model entity (unseen-changes seen model entity (partial alternatives-of entity))]))]
    (into []
          cat
          (pmap (fn [[model entity candidates]]
                  (let [accepted (accepted-of model entity)]
                    (mapv (fn [changes]
                            (let [[changed made] (change-all entity changes true)
                                  expected       (same-of model changed)
                                  identity-paths (map vector (serialization.spec/identity-columns model))]
                              {:model   model
                               :entity  (shrunk changed
                                                (concat identity-paths (map :at made))
                                                #(= expected (same-of model %)))
                               :changes (mapv #(select-keys % [:path :place :put]) changes)}))
                          (pack (solve candidates accepted) accepted))))
                cases))))

(def ^:private other-values
  "The values to try in place of another."
  [{:unexpected true} "unexpected" [["unexpected"]] 1.5 nil])

(defn- keyed? [x] (and (map? x) (every? keyword? (keys x))))

(defn- mistakes
  "The mistakes to try at a place of `entity`: the first value of another type that its schema rejects, its key missing,
  and an unknown key."
  [entity {:keys [path value]}]
  (let [in-list #(assoc % :list (item-list entity path))]
    {:type    (for [other other-values :when (not= (type other) (type value))] (in-list {:put other}))
     :missing (when (keyword? (peek path)) [(in-list {:remove? true})])
     :unknown (when (keyed? value) [(in-list {:path (conj path :unexpected), :put true})])}))

(defn malformed
  "The [[vary]] cases that break every place of the entities of `model->entities` once in each way that its schema
  reports."
  [model->entities]
  (vary model->entities mistakes (fn [model entity] (partial reported model entity)) errors))

(defn- normalized
  "`entity` normalized, or nil when it does not match its schema."
  [entity]
  (try
    (let [k (serialization/key-of entity)]
      (second (first (into [] (serialization/normalize-all [k] (constantly [entity]))))))
    (catch Exception _ nil)))

(defn- normalization-changes?
  [entity]
  (when-let [result (normalized entity)]
    (not= (serialization/entity-yaml result)
          (try (serialization/entity-yaml entity) (catch Exception _ nil)))))

(defn denormalized
  "The [[vary]] cases that give every place of the entities of `model->entities` a value that its schema takes and
  normalization changes: a nil, and an unknown key."
  [model->entities]
  (vary model->entities
        (fn [_entity {:keys [path value]}]
          {:nil     (when (and (keyword? (peek path)) (some? value)) [{:put nil}])
           :unknown (when (keyed? value) [{:path (conj path :unexpected), :put true}])})
        (fn [_model entity]
          (fn [changes]
            (when (and (normalized (first (change-all entity changes true)))
                       (or (next changes)
                           (normalization-changes? (first (change-all entity changes true)))))
              changes)))
        (fn [_model entity] (some? (normalized entity)))))

(defn- missing-reference
  "The reference number `n` to no entity, in place of `x`."
  [x n]
  (cond
    (= x rules/database) (str "Missing Database " n)
    (string? x)          (rules/entity-id "missing" n)
    (< 3 (count x))      (conj rules/table (str "MISSING_" n))
    :else                [rules/database "PUBLIC" (str "MISSING_" n)]))

(defn dangling
  "The `{:model model :entity entity :missing {reference place}}` with a reference to no entity at every place of the
  entities of `model->entities` that holds one of the set `references`."
  [model->entities references]
  (let [seen (volatile! #{})]
    (vec (for [[model entities] model->entities
               :let             [identity? (set (serialization.spec/identity-columns model))
                                 own?      (fn [{:keys [path value]}]
                                             (and (string? value) (= 1 (count path)) (identity? (peek path))))]
               entity           entities
               :let             [[x missing]
                                 (reduce (fn [[x missing] {:keys [path place value]}]
                                           (if-not (and (contains? references value) (not (contains? @seen place)))
                                             [x missing]
                                             (let [reference (missing-reference value (count @seen))]
                                               (vswap! seen conj place)
                                               [(update-at x path (constantly reference)) (assoc missing reference place)])))
                                         [entity {}]
                                         (remove own? (places model entity references)))]
               :when            (seq missing)]
           {:model model, :entity x, :missing missing}))))
