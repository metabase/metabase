(ns metabase.util.performance
  "Pure-Clojure compile-time macro shim for `cljs_ts` (`:macro-paths`)."
  (:refer-clojure :exclude [concat doseq empty? every? first for get-in mapv
                            not-empty reduce run! second select-keys some str
                            update-keys update-vals])
  (:require
   [clojure.core :as core]
   [clojure.walk :as walk]))

(def ^{:arglists '([coll])} empty? "True when `coll` has no elements." core/empty?)
(def ^{:arglists '([coll])} not-empty "Returns `nil` when `coll` is empty, otherwise `coll`." core/not-empty)
(def ^{:arglists '([coll])} first
  "Returns the first item in `coll`, or `nil` when `coll` is empty or `nil`."
  core/first)
(def ^{:arglists '([x])} second
  "Returns the second item in `x`, or `nil` when `x` has fewer than two items."
  core/second)
(def ^{:arglists '([f coll] [f val coll])} reduce "Reduces `coll` using `f`." core/reduce)
(def ^{:arglists '([f coll] [f c1 c2] [f c1 c2 c3] [f c1 c2 c3 & colls])} mapv
  "Eagerly maps `f` over one or more collections into a vector."
  core/mapv)
(def ^{:arglists '([f coll])} mapv-mostly-unchanged
  "Maps `f` over vector `coll`, returning a vector."
  core/mapv)

(defn mapv-indexed
  "Maps `(f idx item)` over `coll`, returning a vector."
  [f coll]
  (into [] (core/map-indexed f) coll))

(def ^{:arglists '([proc coll])} run! "Applies `proc` to each element of `coll`, returning `nil`." core/run!)
(def ^{:arglists '([pred coll])} some "Returns the first logical true `(pred x)` in `coll`, or `nil`." core/some)

(defn find-if
  "Returns the first element `x` of `coll` for which `(pred x)` is truthy, or `nil`."
  [pred coll]
  (unreduced (core/reduce #(when (pred %2) (reduced %2)) nil coll)))

(def ^{:arglists '([pred coll])} every? "True when `(pred x)` is truthy for every element in `coll`." core/every?)

(defn every-key?
  "True when `(pred k)` is truthy for every key in map `m`."
  [pred m]
  (core/every? pred (keys m)))

(defn concat
  "Concatenates `colls` into a vector."
  [& colls]
  (vec (apply core/concat colls)))

(defn dropv
  "Drops `n` elements from `coll`, returning a vector (or a transducer when `coll` is omitted)."
  ([n] (drop n))
  ([n coll] (into [] (drop n) coll)))

(def ^{:arglists '([m keyseq])} select-keys "Returns a map containing only `keyseq` entries from `m`." core/select-keys)
(def ^{:arglists '([m f])} update-keys "Applies `f` to every key of map `m`." core/update-keys)
(def ^{:arglists '([m f])} update-vals "Applies `f` to every value of associative `m`." core/update-vals)
(def ^{:arglists '([m ks] [m ks not-found])} get-in
  "Returns the value in nested associative `m` at `ks`, or `not-found` (`nil` when omitted) if the key path is absent."
  core/get-in)
(def ^{:arglists '([] [x] [x & ys])} str "Concatenates string representations of its arguments." core/str)
(def ^{:arglists '([inner outer form])} walk "Traverses `form` applying `inner` and `outer`." walk/walk)
(def ^{:arglists '([f form])} prewalk "Performs depth-first pre-order traversal of `form` with `f`." walk/prewalk)
(def ^{:arglists '([f form])} postwalk "Performs depth-first post-order traversal of `form` with `f`." walk/postwalk)
(def ^{:arglists '([m])} keywordize-keys
  "Recursively transforms string map keys in `m` to keywords."
  walk/keywordize-keys)

(defmacro for
  "Eager list comprehension returning a vector."
  [seq-exprs & body-exprs]
  (if (= (count seq-exprs) 2)
    `(mapv (fn [~(core/first seq-exprs)] ~@body-exprs) ~(core/second seq-exprs))
    `(vec (core/for ~seq-exprs (do ~@body-exprs)))))

(defmacro doseq
  "Eager side-effecting comprehension over `seq-exprs`."
  [seq-exprs & body-exprs]
  (if (= (count seq-exprs) 2)
    `(run! (fn [~(core/first seq-exprs)] ~@body-exprs) ~(core/second seq-exprs))
    `(core/doseq ~seq-exprs ~@body-exprs)))
