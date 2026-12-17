(ns metabase-enterprise.serialization.test-util.variations
  "Variations of valid entities with every place an entity can hold a value changed: [[malformed]] ones that their
  schemas reject, [[dangling]] ones that refer to entities no file has, and [[denormalized]] ones that normalization
  changes.

  A place is a key below the nearest key or MBQL clause around it, like the `:alias` of `:joins` or the first argument
  of `starts-with`, wherever it is. As many changes as can be told apart go to one entity, and as few entities as a
  greedy search finds have all places."
  (:require
   [clojure.string :as str]
   [malli.core :as mc]
   [malli.transform :as mtx]
   [medley.core :as m]
   [metabase-enterprise.serialization.test-util.rules :as rules]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.malli.decoder :as mu.decoder]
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
  "As many of `changes` as can be made at once, at most `limit` and in order: none may be at or around the place, or the
  `:list`, of another. Those in a `:list` are made in a copy of its item, so they stay out of the way of others."
  [limit changes]
  (letfn [(clash? [{path :path own :list} {other :path, others :list}]
            (cond
              (and own others) false
              own              (prefix? other own)
              others           (prefix? path others)
              :else            (or (prefix? path other) (prefix? other path))))]
    (reduce (fn [made change]
              (cond
                (= limit (count made))     (reduced made)
                (some #(clash? % change) made) made
                :else                      (conj made change)))
            []
            changes)))

(defn- change-all
  "`[entity changes]`: `entity` with each of `changes`, [[compatible]] ones, made when `change?`, and the changes with
  the path each is `:at`. A change in a `:list` is made in a copy of its item, added to the list."
  [entity changes change?]
  (let [changed (fn [x path c] (cond
                                 (not change?) x
                                 (seq path)    (change x path c)
                                 :else         (:put c)))]
    (reduce (fn [[x made] {:keys [path] own :list :as c}]
              (if own
                (let [n     (count own)
                      below (subvec path (inc n))
                      item  (changed (nth (get-in entity own) (nth path n)) below c)]
                  [(update-at x own #(conj (vec %) item))
                   (conj made (assoc c :at (into (conj own (count (get-in x own))) below)))])
                [(changed x path c) (conj made (assoc c :at path))]))
            [entity []]
            (sort-by (comp some? :list) changes))))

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

(defn- anywhere
  "`errors`, whichever items of their lists they are in, with how often each occurs."
  [errors]
  (frequencies (map (fn [[in path]] [(remove int? in) (remove int? path)]) errors)))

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

(defn- pack
  "The lists of changes of `solved` in as few lists as a greedy search finds, each still `accepted` as a whole."
  [solved accepted]
  (reduce (fn [packed changes]
            (or (first (keep-indexed (fn [i others]
                                       (let [together (compatible Long/MAX_VALUE (into others changes))]
                                         (when (and (= (count together) (+ (count others) (count changes)))
                                                    (= (count together) (count (accepted together))))
                                           (assoc packed i together))))
                                     packed))
                (conj packed (vec changes))))
          []
          (sort-by (comp - count) solved)))

(defn- without
  "`x` without the keys and the items at the set of paths `dropped`."
  [x path dropped]
  (letfn [(kept [[k v]]
            (let [path (conj path k)]
              (when-not (dropped path)
                [[k (without v path dropped)]])))]
    (cond
      (map? x)        (into (empty x) (mapcat kept) x)
      (sequential? x) (into [] (comp (map-indexed vector) (mapcat kept) (map peek)) x)
      :else           x)))

(defn- spare-parts
  "The paths of the largest parts of what is at `path` of `x` that are not at or around one of `paths`: the keys of its
  maps, or with `items?` the items of its lists."
  [x path paths items?]
  (let [value (if (seq path) (get-in x path) x)]
    (when (and (coll? value) (not-any? #(prefix? % path) paths))
      (mapcat (fn [k]
                (let [path (conj path k)]
                  (cond
                    (= [:serdes/meta] path)                  nil
                    (some (partial prefix? path) paths)      (spare-parts x path paths items?)
                    (if items?
                      (and (sequential? value) (not (clause? value)))
                      (map? value))                          [path]
                    :else                                    (spare-parts x path paths items?))))
              (if (map? value) (keys value) (range (count value)))))))

(defn- without-keys
  "`x` without the keys, at any depth, that are not at or around one of `paths` and that its errors, the result of
  `errors-of`, stay the same without. Each error that a missing key makes or hides tells the keys to keep."
  [x paths errors-of]
  (let [expected (errors-of x)
        related? (fn [part [in]]
                   (let [part (comparable-path part)] (or (prefix? part in) (prefix? in part))))]
    (loop [dropped #{}
           parts   (spare-parts x [] paths false)
           kept    []]
      (if (empty? parts)
        (if (empty? kept)
          (without x [] dropped)
          (recur dropped (mapcat #(spare-parts x % paths false) kept) []))
        (let [actual  (errors-of (without x [] (into dropped parts)))
              changed (concat (remove expected actual) (remove actual expected))
              needed  (filter (fn [part] (some (partial related? part) changed)) parts)]
          (cond
            (empty? changed) (recur (into dropped parts) nil kept)
            (seq needed)     (recur dropped (remove (set needed) parts) (into kept needed))
            :else            (recur dropped nil (into kept parts))))))))

(defn- without-items
  "`x` without the items of its lists that are not at or around one of `paths` and that `same?` holds without."
  [x paths same?]
  (letfn [(drop-parts [dropped parts]
            (let [more (into dropped parts)]
              (cond
                (empty? parts)              dropped
                (same? (without x [] more)) more
                (next parts)                (reduce drop-parts dropped (split-at (quot (count parts) 2) parts))
                :else                       dropped)))]
    (without x [] (drop-parts #{} (spare-parts x [] paths true)))))

(defn- cover
  "`[model entity items]` for few of the entities of `model->entities` that together have every item, each with those of
  its items that the ones before it lack. `items-of` gives the items of a model and an entity, and `id-of` what makes
  two items the same. The models come in their order, but Dashboard and Card first: their lists of dashcards and stages
  have room for every mistake in the settings and queries that others have too."
  [model->entities items-of id-of]
  (let [models (concat (filter model->entities [:model/Dashboard :model/Card]) (keys model->entities))]
    (loop [[model & more :as models] (distinct models)
           remaining                 nil
           seen                      #{}
           covering                  []]
      (if-not model
        covering
        (let [unseen                (fn [[entity items]] [entity (into [] (remove (comp seen id-of)) items)])
              remaining             (or remaining (mapv (juxt identity (partial items-of model)) (get model->entities model)))
              remaining             (filterv (comp seq peek) (map unseen remaining))
              [entity items :as at] (first (sort-by (comp - count peek) remaining))]
          (if at
            (recur models remaining (into seen (map id-of) items) (conj covering [model entity items]))
            (recur more nil seen covering)))))))

(defn- reference?
  "Whether `x` is a reference to a Table or a Field, which breaks as a whole."
  [x]
  (and (sequential? x) (= rules/database (first x))))

(defn- changes-of
  "The `alternatives-of` each place of `entity`, lists of alternatives by their kind, once for each place and kind."
  [alternatives-of model entity]
  (->> (for [{:keys [place] :as at} (places model entity reference?)
             [kind alternatives]    (alternatives-of entity at)
             :when                  (seq alternatives)]
         (mapv #(merge (select-keys at [:path :place]) {:id [place kind]} %) alternatives))
       (m/distinct-by (comp :id first))
       vec))

(defn- vary
  "The `{:model model :entity entity :changes changes}` that make the changes `alternatives-of` gives for each place of
  the entities of `model->entities`, without the parts of the entities that their errors do not need, which
  `errors-of` gives for a model and an entity. `accepted-of` is a fn of the model and the entity, returning the fn that
  [[solve]] takes."
  [model->entities alternatives-of accepted-of errors-of]
  (let [cases (cover model->entities (partial changes-of alternatives-of) (comp :id first))]
    (into []
          cat
          (pmap (fn [[model entity candidates]]
                  (let [accepted (accepted-of model entity)]
                    (mapv (fn [changes]
                            (let [[changed made] (change-all entity changes true)
                                  paths          (into (mapv vector (serialization.spec/identity-columns model)) (map :at) made)
                                  expected       (anywhere (errors-of model changed))]
                              {:model   model
                               :entity  (-> (without-keys changed paths (partial errors-of model))
                                            (without-items paths #(= expected (anywhere (errors-of model %)))))
                               :changes (mapv #(select-keys % [:id :path :put]) changes)}))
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

(defn- decoded-errors
  "The [[errors]] of `entity`, an entity of `model`, that are left once it is decoded as normalization does."
  [model entity]
  (errors model (try
                  ((mu.decoder/decoder (serialization.spec/schema model)) (serialization.entity/external-entity model entity))
                  (catch Exception _ entity))))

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
        decoded-errors))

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
  (let [places-of (fn [model entity]
                    (let [identity? (set (serialization.spec/identity-columns model))]
                      (->> (places model entity references)
                           (filter (comp references :value))
                           (remove (fn [{:keys [path value]}]
                                     (and (string? value) (= 1 (count path)) (identity? (peek path)))))
                           (m/distinct-by :place)
                           vec)))
        numbers   (volatile! -1)]
    (mapv (fn [[model entity places]]
            (let [missing (mapv #(assoc % :reference (missing-reference (:value %) (vswap! numbers inc))) places)]
              {:model   model
               :entity  (reduce (fn [x {:keys [path reference]}] (update-at x path (constantly reference))) entity missing)
               :missing (into {} (map (juxt :reference :place)) missing)}))
          (cover model->entities places-of :place))))
