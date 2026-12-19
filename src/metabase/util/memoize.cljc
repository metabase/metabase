(ns metabase.util.memoize
  "Memoization helpers.

  The cross-platform primitives are [[fast-memo]] and [[fast-bounded]] for memoizing single-argument functions, and
  [[fast-interner]] for interning (deduping equal values to one shared instance, rather than caching a function's
  outputs). In CLJS these are backed by a plain map in an atom, since CLJS is single-threaded.

  In CLJ only, this also re-exports `memo`, `lru` and `memoizer` from `clojure.core.memoize`, and defines [[bounded]]
  on top of them, for functions with several arguments or callers that need the `clojure.core.memoize` API (such as
  `memo-clear!`)."
  #?(:clj
     (:require
      [clojure.core.memoize :as memoize]
      [metabase.util.memoize.impl.bounded :as bounded]
      [metabase.util.namespaces :as shared.ns]))
  #?(:clj
     (:import (java.util.concurrent ConcurrentHashMap))))

#?(:clj
   (shared.ns/import-fns
    [memoize
     lru
     memoizer
     memo]))

#?(:clj
   (defn bounded
     "Memoizes a function with zero overhead on a *hit*, but keeping to a bounded size.

  This is intended for functions that have many calls and nearly always *hit*. We want to use [[memo]] but are
  concerned about leaking memory if the set of inputs isn't bounded.

  It works by checking the cache size only on a *miss*: if it has reached the (configurable) threshold, then **discard
  the cache** and start over with an empty map. There's no bookkeeping overhead on a *hit*, which keeps the frequent
  hits very fast. The cost is that it will occasionally recompute even the most frequently hit values.

  The threshold is intended to be big enough to hold everything forever! It's just there as a safety valve in case
  the input set is larger than expected.

  This is not quite a drop-in replacement for [[memo]] (or `clojure.core/memoize`) because those will *never* call the
  inner function twice for the same arguments, but this will.

  Default `:bounded/threshold` is 1024. CLJ only; in cross-platform code use [[fast-bounded]]."
     ([f] (bounded f :bounded/threshold 1024))
     ([f tkey threshold]
      (assert (= tkey :bounded/threshold) (str "wrong parameter tkey " tkey))
      (memoize/memoizer f (bounded/bounded-cache-factory {} threshold) {}))))

(defn fast-interner
  "Interner: collapses `=`-equal values to a single shared (`identical?`) instance, optionally
  normalizing each value through `canon-fn` first. Like [[fast-memo]] but with two differences
  that matter for interning:

  - It stores the *canonical* value `(canon-fn x)` as the cache key, not the lookup argument `x`,
    so the object retained forever is the canonical one (e.g. a copy whose strings are pooled),
    and the un-normalized input is discarded. `canon-fn` therefore **must return a value `=` to
    its argument** — it normalizes *within* an equivalence class (pool the contents, reorder a
    map) without changing equality. The zero-arg arity uses `identity` (intern values as-is).
  - Concurrent callers converge on a single canonical instance even on a simultaneous miss.
  - `nil` is returned unchanged without calling `canon-fn` or adding an entry to the cache.

  In CLJ this is backed by a `ConcurrentHashMap`, so it is thread-safe; `canon-fn` may run more
  than once for the same value under contention (extra results are discarded), so it must be pure.
  Non-nil values must have a good `Object.hashCode` (Clojure values qualify). Like
  [[fast-memo]] it doesn't support the memoization API (`memo-swap!`, `memoized?`, etc.).

  In CLJS (single-threaded) this is a plain atom-backed map with the same contract."
  ([] (fast-interner identity))
  ([canon-fn]
   ;; `if-some` rather than `or` on the lookups so that a cached `false` counts as a hit
   #?(:clj  (let [cache (ConcurrentHashMap.)]
              (fn [x]
                (when (some? x)
                  (if-some [cached (.get cache x)]
                    cached
                    (let [canon (canon-fn x)]
                      ;; key by `canon`, not `x`: `canon` = `x`, so this lookup/insert hits the
                      ;; same bin a later equal input would, while retaining the canonical object.
                      (if-some [existing (.putIfAbsent cache canon canon)]
                        existing
                        canon))))))
      :cljs (let [cache (atom {})]
              (fn [x]
                (when (some? x)
                  (if-some [cached (get @cache x)]
                    cached
                    (let [canon (canon-fn x)]
                      (swap! cache assoc canon canon)
                      canon))))))))

(def ^:private missing-sentinel #?(:clj (Object.) :cljs #js {}))

(defn fast-bounded
  "Like [[fast-memo]], but keeping to a bounded size: when the cache reaches the threshold, it is emptied and starts
  over. Use it where the set of inputs could grow without bound. The threshold is a safety valve, meant to be big
  enough to hold every input normally. `f` may run multiple times for the same argument if the function is invoked
  concurrently. Default `:bounded/threshold` is 1024."
  ([f] (fast-bounded f :bounded/threshold 1024))
  ([f tkey threshold]
   (assert (= tkey :bounded/threshold) (str "wrong parameter tkey " tkey))
   #?(:clj (let [cache (ConcurrentHashMap.)]
             (fn [k]
               (let [cached (.getOrDefault cache k missing-sentinel)]
                 (if (identical? cached missing-sentinel)
                   (let [v (f k)]
                     (when (some? v)
                       (when (and threshold (>= (.size cache) threshold))
                         ;; If the cache gets too large, empty it in place.
                         (.clear cache))
                       (.putIfAbsent cache k v))
                     v)
                   cached))))
      :cljs (let [cache (atom {})]
              (fn [k]
                (let [cached (get @cache k missing-sentinel)]
                  (if (identical? cached missing-sentinel)
                    (let [v (f k)]
                      (when (and threshold (>= (count @cache) threshold))
                        (reset! cache {}))
                      (swap! cache assoc k v)
                      v)
                    cached)))))))

(defn fast-memo
  "Memoize a function with a single argument, where that argument makes a good map key. In CLJ, this uses
  `ConcurrentHashMap` for a significant speedup. The key should have a good `Object.hashCode`. In CLJS, this is a
  persistent map in an atom, compared with `=`.

  See this thread for an analysis of the performance https://metaboat.slack.com/archives/C04CYTEL9N2/p1702671632956539

  This doesn't support the `clojure.core.memoize` API like `memo-clear!`, `memoized?` etc."
  [f]
  (fast-bounded f :bounded/threshold nil))

(defn one-key-identical-memo
  "Memoize a function for precisely a single last seen key. One, two, and three-arg functions are supported. If the
  memoized function is called with identical key again, the cached value gets returned, otherwise the cache is
  updated.

  This doesn't support the `clojure.core.memoize` API like `memo-clear!`, `memoized?` etc."
  [f]
  (let [cache (atom nil)]
    (fn
      ([a]
       (let [*cache @cache]
         (when-not (and *cache (= (count *cache) 2) (identical? (nth *cache 1) a))
           (reset! cache [(f a) a])))
       (nth @cache 0))
      ([a b]
       (let [*cache @cache]
         (when-not (and *cache (= (count *cache) 3) (identical? (nth *cache 1) a) (identical? (nth *cache 2) b))
           (reset! cache [(f a b) a b])))
       (nth @cache 0))
      ([a b c]
       (let [*cache @cache]
         (when-not (and *cache (= (count *cache) 4) (identical? (nth *cache 1) a) (identical? (nth *cache 2) b)
                        (identical? (nth *cache 3) c))
           (reset! cache [(f a b c) a b c])))
       (nth @cache 0)))))
