(ns metabase.util.match.impl
  "Internal implementation of the MBQL `match` and `replace` macros. Don't use these directly."
  (:refer-clojure :exclude [get-in empty? sequential?])
  (:require
   [metabase.util.performance :as perf :refer [get-in empty?]]
   [net.cgrand.macrovich :as macros]))

(defn update-in-unless-empty
  "Like `update-in`, but only updates if the existing value is non-empty."
  [m ks f]
  (if (empty? (get-in m ks))
    m
    (update-in m ks f)))

(defmacro collection?
  "Return true if `obj` is a persistent collection. A macro for performance reasons."
  [obj]
  (macros/case
    :clj `(instance? clojure.lang.IPersistentCollection ~obj)
    :cljs `(clojure.core/coll? ~obj)))

(defn sequential?
  "Return true if `obj` is a sequential collection. Has inline arity for performance reasons."
  #?(:clj {:inline (fn [obj] `(instance? clojure.lang.Sequential ~obj))} :cljs {})
  [obj]
  (clojure.core/sequential? obj))

(defmacro sequential!
  "Return nil if `obj` is not a sequential collection (vector, list, seq), otherwise return `obj` unchanged. A macro for
  performance reasons."
  [obj]
  (macros/case
    :clj (if (symbol? obj)
           `(when (sequential? ~obj) ~obj)
           `(let [obj# ~obj] (sequential! obj#)))
    :cljs `(let [obj# ~obj]
             (when (sequential? obj#) obj#))))

(defn drop-rest
  "Return the elements of a sequential `coll` after the first `n`, for the `& rest` part of a vector pattern. Vectors
  give a (cheap) subvector, other sequential collections give the remaining seq, which is a list for lists."
  [n coll]
  (if (vector? coll)
    (perf/dropv n coll)
    (nthrest coll n)))

(defn map!
  "Return nil if `obj` is not a map, otherwise return `obj`."
  [obj]
  (when (map? obj) obj))

(defmacro count=
  "Return true if collection `coll` has precisely `cnt` elements in it. A macro for performance reasons."
  [coll cnt]
  `(= (~(macros/case
          :clj `clojure.lang.RT/count
          :cljs `count) ~coll) ~cnt))

(defmacro count>=
  "Return true if collection `coll` has `cnt` elements or more.  A macro for performance reasons."
  [coll cnt]
  `(>= (~(macros/case
           :clj `clojure.lang.RT/count
           :cljs `count) ~coll) ~cnt))

(defn wrap-nil
  "If `value` is nil, return `::wrapped-nil`, otherwise return `value`."
  [value]
  (if (nil? value) ::wrapped-nil value))

(defn unwrap-nil
  "If `value` is `::wrapped-nil`, return nil, otherwise return `value`."
  {:inline (fn [value] `(let [v# ~value] (when-not (identical? v# ::wrapped-nil) v#)))}
  [value]
  (when-not (#?(:clj identical? :cljs keyword-identical?) value ::wrapped-nil) value))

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

(defmacro match-one-in-collection
  "Internal impl for `match-one`. If `form` is a collection or an eduction, call `match-fn` to recursively look for
  matches in it.
  `clause-parents` is a sequence of keywords naming the parent top-level keys and clauses of the match."
  [match-fn form clause-parents]
  (if (symbol? form)
    ;; This check comes first and inlined outside because most values in a query are scalars. Not invoking the
    ;; function on them saves quite a bit of time on dispach.
    `(when ~(macros/case
              :clj `(instance? clojure.lang.IPersistentCollection ~form)
              :cljs `(coll? ~form))
       (match-one-in-collection* ~match-fn ~form ~clause-parents))
    `(let [form# ~form] (match-one-in-collection ~match-fn form# ~clause-parents))))

(defn match-one-in-collection*
  "See [[match-one-in-collection]]."
  [match-fn form clause-parents]
  (cond
    #?(:clj (instance? clojure.lang.IPersistentMap form)
       :cljs (map? form))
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
