(ns metabase.util.performance
  "Pure-Clojure compile-time macro shim for `cljs_ts` (`:macro-paths`).
  Matches the pure-Clojure semantics of `src/metabase/util/performance.cljc`."
  (:refer-clojure :exclude [concat doseq empty? every? first for get-in mapv
                            not-empty reduce run! second select-keys some str
                            update-keys update-vals])
  (:require
   [clojure.core :as core]))

(defn add-original-meta
  "Transfer metadata from `og-form` to `coll`."
  [coll og-form]
  (when-not (nil? coll)
    (with-meta coll (meta og-form))))

(def ^{:arglists '([coll])} empty? "True when `coll` has no elements." core/empty?)
(def ^{:arglists '([coll])} not-empty "Returns `nil` when `coll` is empty, otherwise `coll`." core/not-empty)
(def ^{:arglists '([coll])} first
  "Returns the first item in `coll`, or `nil` when `coll` is empty or `nil`."
  core/first)
(def ^{:arglists '([x])} second
  "Returns the second item in `x`, or `nil` when `x` has fewer than two items."
  core/second)

(defn reduce
  "Like `clojure.core/reduce`, and also supports reducing 2, 3, or 4 collections in lockstep."
  ([f coll]
   (if-let [s (seq coll)]
     (core/reduce f (core/first s) (next s))
     (f)))
  ([f init coll1]
   (if (nil? coll1)
     init
     (core/reduce f init coll1)))
  ([f init coll1 coll2]
   (loop [res init
          s1  (seq coll1)
          s2  (seq coll2)]
     (if (and s1 s2)
       (let [res (f res (core/first s1) (core/first s2))]
         (if (reduced? res)
           @res
           (recur res (next s1) (next s2))))
       res)))
  ([f init coll1 coll2 coll3]
   (loop [res init
          s1  (seq coll1)
          s2  (seq coll2)
          s3  (seq coll3)]
     (if (and s1 s2 s3)
       (let [res (f res (core/first s1) (core/first s2) (core/first s3))]
         (if (reduced? res)
           @res
           (recur res (next s1) (next s2) (next s3))))
       res)))
  ([f init coll1 coll2 coll3 coll4]
   (loop [res init
          s1  (seq coll1)
          s2  (seq coll2)
          s3  (seq coll3)
          s4  (seq coll4)]
     (if (and s1 s2 s3 s4)
       (let [res (f res (core/first s1) (core/first s2) (core/first s3) (core/first s4))]
         (if (reduced? res)
           @res
           (recur res (next s1) (next s2) (next s3) (next s4))))
       res))))

(def ^{:arglists '([f coll] [f c1 c2] [f c1 c2 c3] [f c1 c2 c3 & colls])} mapv
  "Eagerly maps `f` over one or more collections into a vector."
  core/mapv)

(defn mapv-mostly-unchanged
  "Maps `f` over vector `coll`, returning `coll` unchanged when every element is identical."
  [f coll]
  (if (map-entry? coll)
    (core/mapv f coll)
    (reduce-kv (fn [v idx el]
                 (let [el' (f el)]
                   (if (identical? el' el)
                     v
                     (assoc v idx el'))))
               coll coll)))

(defn mapv-indexed
  "Maps `(f idx item)` over `coll`, returning a vector."
  [f coll]
  (if (nil? coll)
    []
    (into [] (core/map-indexed f) coll)))

(defn remove-by-index
  "Remove an item with the given `index` from vector `v`, returning a vector."
  [v index]
  (let [n (count v)]
    (core/reduce (fn [acc i]
                   (if (= i index)
                     acc
                     (conj acc (nth v i))))
                 []
                 (range n))))

(def ^{:arglists '([proc coll])} run! "Applies `proc` to each element of `coll`, returning `nil`." core/run!)

(defn juxt*
  "Like `clojure.core/juxt`, but accepts a collection of functions instead of varargs."
  [fns]
  (let [fns (vec fns)]
    (fn
      ([] (core/mapv #(%) fns))
      ([x] (core/mapv #(% x) fns))
      ([x y] (core/mapv #(% x y) fns))
      ([x y z] (core/mapv #(% x y z) fns))
      ([x y z & args] (core/mapv #(apply % x y z args) fns)))))

(def ^{:arglists '([pred coll])} some "Returns the first logical true `(pred x)` in `coll`, or `nil`." core/some)

(defn find-if
  "Returns the first element `x` of `coll` for which `(pred x)` is truthy, or `nil`."
  [pred coll]
  (unreduced (core/reduce #(when (pred %2) (reduced %2)) nil coll)))

(def ^{:arglists '([pred coll])} every? "True when `(pred x)` is truthy for every element in `coll`." core/every?)

(defn every-key?
  "True when `(pred k)` is truthy for every key in map `m`."
  [pred m]
  (reduce-kv (fn [_ k _] (if (pred k) true (reduced false))) true m))

(defn concat
  "Concatenates `colls` into a vector."
  [& colls]
  (vec (apply core/concat colls)))

(defn insert
  "Insert `el` at position `pos` into `v`, returning a vector.
  Throws if `pos` is negative or greater than `(count v)`."
  [v pos el]
  (let [v (vec v)
        n (count v)]
    (when-not (<= 0 pos n)
      (throw (ex-info "Position should be in the range [0; N] of vector." {:pos pos, :count n})))
    (-> (subvec v 0 pos)
        (conj el)
        (into (subvec v pos n)))))

(defn transpose
  "Like `(apply mapv vector coll-of-colls)`."
  [coll-of-colls]
  (if (core/empty? coll-of-colls)
    []
    (apply core/mapv vector coll-of-colls)))

(defn dropv
  "Drops `n` elements from `coll`, returning a vector (or a transducer when `coll` is omitted)."
  ([n] (drop n))
  ([n coll]
   (cond
     (vector? coll) (if (> (count coll) n) (subvec coll n) [])
     (nil? coll)    []
     :else          (into [] (drop n) coll))))

(def ^{:arglists '([m keyseq])} select-keys "Returns a map containing only `keyseq` entries from `m`." core/select-keys)

(defn update-keys
  "Applies `f` to every key of map `m`, preserving metadata and identity when unchanged."
  [m f]
  (if (nil? m)
    {}
    (let [res (reduce-kv (fn [acc k v]
                           (let [k' (f k)]
                             (if (or (identical? k k') (= k k'))
                               acc
                               (-> acc
                                   (dissoc k)
                                   (assoc k' v)))))
                         m m)]
      (if (identical? res m)
        m
        (add-original-meta res m)))))

(defn update-vals
  "Applies `f` to every value of map or vector `coll`, preserving type, metadata, and identity when unchanged."
  [coll f]
  (if (nil? coll)
    {}
    (let [res (reduce-kv (fn [acc k v]
                           (let [v' (f v)]
                             (if (or (identical? v v') (= v v'))
                               acc
                               (assoc acc k v'))))
                         coll coll)]
      (if (identical? res coll)
        coll
        (add-original-meta res coll)))))

(def ^{:arglists '([m ks] [m ks not-found])} get-in
  "Returns the value in nested associative `m` at `ks`, or `not-found` (`nil` when omitted) if the key path is absent."
  core/get-in)

(def ^{:arglists '([] [x] [x & ys])} str "Concatenates string representations of its arguments." core/str)

(defn kv-reduce
  "Like `reduce-kv`, but reduces a record over its entries, since a record may implement its own reduce."
  [f init m]
  (if (record? m)
    (core/reduce (fn [acc e] (f acc (key e) (val e))) init (seq m))
    (reduce-kv f init m)))

(defn- walk*
  [inner inner-val outer form]
  (cond
    (not (coll? form))
    (outer form)

    (map? form)
    (let [[res _] (kv-reduce (fn [[m new-keys] k v]
                               (let [k' (inner k)
                                     v' (if inner-val (inner-val k v) (inner v))]
                                 (if (identical? k' k)
                                   (if (identical? v' v)
                                     [m new-keys]
                                     [(assoc m k' v') new-keys])
                                   (let [new-keys (conj (or new-keys #{}) k')]
                                     [(if (contains? new-keys k)
                                        (assoc m k' v')
                                        (-> m (dissoc k) (assoc k' v')))
                                      new-keys]))))
                             [form nil]
                             form)]
      (outer (if (identical? res form) form (add-original-meta res form))))

    (vector? form)
    (let [res (mapv-mostly-unchanged inner form)]
      (outer (if (identical? res form) form (add-original-meta res form))))

    (seq? form)
    (outer (add-original-meta (or (seq (core/mapv inner form)) ()) form))

    (set? form)
    (let [first-change (core/reduce (fn [n x]
                                      (let [x' (inner x)]
                                        (if (identical? x' x) (inc n) (reduced [n x']))))
                                    0 form)]
      (outer (if (vector? first-change)
               (let [[n x'] first-change]
                 (-> (into (empty form) (take n) form)
                     (conj x')
                     (into (comp (drop (inc n)) (map inner)) form)
                     (add-original-meta form)))
               form)))

    :else
    (outer (add-original-meta (into (empty form) (map inner) form) form))))

(defn walk
  "Traverses `form` applying `inner` (and optional `inner-val` for map values) and `outer`.
  Walks map keys and values separately rather than visiting `MapEntry` pairs."
  ([inner outer form]
   (walk* inner nil outer form))
  ([inner inner-val outer form]
   (walk* inner inner-val outer form)))

(defn prewalk
  "Performs depth-first pre-order traversal of `form` with `f`, walking map keys and values separately."
  [f form]
  (walk (fn prewalker [form] (walk prewalker identity (f form))) identity (f form)))

(defn postwalk
  "Performs depth-first post-order traversal of `form` with `f`, walking map keys and values separately."
  [f form]
  (walk (fn postwalker [form] (walk postwalker f form)) f form))

(defn keywordize-keys
  "Recursively transforms string map keys in `m` to keywords, preserving original metadata."
  [m]
  (postwalk
   (fn [form]
     (if (map? form)
       (let [res (reduce-kv (fn [acc k v]
                              (if (string? k)
                                (-> acc (dissoc k) (assoc (keyword k) v))
                                acc))
                            form form)]
         (if (identical? res form)
           form
           (add-original-meta res form)))
       form))
   m))

(defn- validate-seq-exprs! [macro-name seq-exprs]
  (when-not (vector? seq-exprs)
    (throw (ex-info (core/str macro-name " requires a vector for its binding")
                    {::seq-exprs seq-exprs})))
  (when-not (even? (count seq-exprs))
    (throw (ex-info (core/str macro-name " requires an even number of forms in binding vector")
                    {::seq-exprs seq-exprs})))
  (when-not (core/every? #{:let :while :when} (filter keyword? (take-nth 2 seq-exprs)))
    (throw (ex-info (core/str macro-name " received an invalid keyword in binding vector")
                    {::seq-exprs seq-exprs})))
  (when (and (seq seq-exprs) (keyword? (core/first seq-exprs)))
    (throw (ex-info (core/str macro-name " cannot start binding vector with modifier " (core/first seq-exprs))
                    {::seq-exprs seq-exprs}))))

(defmacro for
  "Eager list comprehension returning a vector."
  {:style/indent 1}
  [seq-exprs & body-exprs]
  (validate-seq-exprs! "for" seq-exprs)
  (if (= (count seq-exprs) 2)
    `(mapv (fn [~(core/first seq-exprs)] ~@body-exprs) ~(core/second seq-exprs))
    `(vec (core/for ~seq-exprs (do ~@body-exprs)))))

(defmacro doseq
  "Eager side-effecting comprehension over `seq-exprs`."
  {:style/indent 1}
  [seq-exprs & body-exprs]
  (validate-seq-exprs! "doseq" seq-exprs)
  (if (= (count seq-exprs) 2)
    `(run! (fn [~(core/first seq-exprs)] ~@body-exprs) ~(core/second seq-exprs))
    `(core/doseq ~seq-exprs ~@body-exprs)))
