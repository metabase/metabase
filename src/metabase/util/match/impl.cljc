(ns metabase.util.match.impl
  "Internal implementation of the MBQL `match` and `replace` macros. Don't use these directly."
  (:refer-clojure :exclude [get-in empty?])
  (:require
   [metabase.util.performance :as perf :refer [get-in empty?]]))

(defn update-in-unless-empty
  "Like `update-in`, but only updates if the existing value is non-empty."
  [m ks f]
  (if (empty? (get-in m ks))
    m
    (update-in m ks f)))

;;; The `:inline` versions below only apply in Clojure, where they save a call on every value a match looks at.
;;; ClojureScript calls the functions.

(defn sequential!
  "Return nil if `obj` is not a sequential collection (vector, list, seq), otherwise return `obj` unchanged.
  A sequential value that isn't a collection, such as an eduction, gives nil."
  #?(:clj {:inline (fn [obj] `(let [o# ~obj]
                                (when (and (instance? clojure.lang.Sequential o#) (coll? o#)) o#)))})
  [obj]
  (when (and (coll? obj) (sequential? obj)) obj))

(defn walkable?
  "Return true if a match walk looks inside `x`: a collection or an eduction."
  ;; Inlined in Clojure, since it runs on every value a walk visits. An eduction is the one sequential value in core
  ;; that isn't a collection, and a check for its class is cheaper on a keyword or a string than `sequential?`.
  #?(:clj {:inline (fn [x] `(let [x# ~x] (or (coll? x#) (instance? clojure.core.Eduction x#))))})
  [x]
  (or (coll? x) (instance? #?(:clj clojure.core.Eduction :cljs Eduction) x)))

(defn drop-rest
  "Return the elements of a sequential `coll` after the first `n`, for the `& rest` part of a vector pattern. Vectors
  give a (cheap) subvector, other sequential collections give the remaining seq, which is a list for lists."
  [n coll]
  (if (vector? coll)
    (perf/dropv n coll)
    (nthrest coll n)))

(defn map!
  "Return nil if `obj` is not a map, otherwise return `obj`."
  #?(:clj {:inline (fn [obj] `(let [o# ~obj] (when (instance? clojure.lang.IPersistentMap o#) o#)))})
  [obj]
  (when (map? obj) obj))

(defn count-up-to
  "Return the number of elements in `coll`. For a lazy sequence, stop counting at `limit`, since it can be infinite."
  #?(:clj {:inline (fn [limit coll]
                     `(let [coll# ~coll]
                        (if (or (nil? coll#) (instance? clojure.lang.Counted coll#))
                          (count coll#)
                          (bounded-count ~limit coll#))))})
  [limit coll]
  (bounded-count limit coll))

(defn count=
  "Return true if collection `coll` has precisely `cnt` elements in it."
  #?(:clj {:inline (fn [coll cnt] `(= (count-up-to (inc ~cnt) ~coll) ~cnt))})
  [coll cnt]
  (= (count-up-to (inc cnt) coll) cnt))

(defn count>=
  "Return true if collection `coll` has `cnt` elements or more."
  #?(:clj {:inline (fn [coll cnt] `(>= (count-up-to ~cnt ~coll) ~cnt))})
  [coll cnt]
  (>= (count-up-to cnt coll) cnt))

(defn wrap-nil
  "If `value` is nil, return `::wrapped-nil`, otherwise return `value`."
  [value]
  (if (nil? value) ::wrapped-nil value))

(defn unwrap-nil
  "If `value` is `::wrapped-nil`, return nil, otherwise return `value`."
  #?(:clj {:inline (fn [value] `(let [v# ~value] (when-not (identical? v# ::wrapped-nil) v#)))})
  [value]
  (when-not (= value ::wrapped-nil) value))

(defn- maybe-add-to-parents [clause-parents k]
  (if (and clause-parents k)
    (conj clause-parents k)
    clause-parents))

(defn- match-kv-fn
  "Return a `reduce-kv` step that calls `match-fn` on each key, then on its value, and stops at the first match.
  Like `clojure.walk`, it visits each key before its value. Keys don't add themselves to `clause-parents`."
  [match-fn clause-parents]
  (fn [_ k v]
    (if-some [match (match-fn k clause-parents)]
      (reduced match)
      (when-some [match (match-fn v (maybe-add-to-parents clause-parents k))]
        (reduced match)))))

(defn match-one-in-collection
  "Internal impl for `match-one`. If `form` is a collection or an eduction, call `match-fn` to recursively look for
  matches in it.
  `clause-parents` is a sequence of keywords naming the parent top-level keys and clauses of the match."
  [match-fn form clause-parents]
  {:pre [(fn? match-fn)]}
  (cond
    ;; This check comes first because most values in a query are keywords, strings and numbers.
    (not (walkable? form))
    nil

    (map? form)
    (perf/kv-reduce (match-kv-fn match-fn clause-parents) nil form)

    (sequential? form)
    (let [fst     (first form)
          parents (maybe-add-to-parents clause-parents (when (keyword? fst) fst))]
      (reduce (fn [_ v]
                (when-some [match (match-fn v parents)]
                  (reduced match)))
              nil form))

    ;; Sets don't contribute to `clause-parents`.
    (set? form)
    (reduce (fn [_ v]
              (when-some [match (match-fn v clause-parents)]
                (reduced match)))
            nil form)))

(defn replace-in-collection
  "Internal impl for `replace` when it uses `&parents`. Recursively replace values in a collection using a
  `replace-fn`, which is called as `(replace-fn x parents)`. Walks the collection with
  [[metabase.util.performance/walk]]; this function only keeps track of `&parents`:

  - a map value adds its key;
  - an element of a sequential collection adds the collection's head keyword, if it has one;
  - map keys and set elements don't add anything."
  [replace-fn form clause-parents]
  (let [elem-parents (if (sequential? form)
                       (maybe-add-to-parents clause-parents (let [fst (first form)] (when (keyword? fst) fst)))
                       clause-parents)]
    (perf/walk #(replace-fn % elem-parents)
               (fn [k v] (replace-fn v (maybe-add-to-parents clause-parents k)))
               identity
               form)))
