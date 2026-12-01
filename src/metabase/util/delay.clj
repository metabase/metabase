(ns metabase.util.delay
  "Re-implementation of `delay` with custom behavior."
  (:require
   [metabase.util :as u])
  (:import
   (java.util.concurrent.locks ReentrantLock)))

(set! *warn-on-reflection* true)

(deftype DelayWithTTL [ttl-ms f state, ^ReentrantLock lock]
  clojure.lang.IDeref
  (deref [_]
    (.lock lock)
    (try (let [[computed val] @state]
           (if (or (nil? computed) (> (u/since-ms computed) ttl-ms))
             (let [timer   (u/start-timer)
                   new-val (f)]
               (reset! state [timer new-val])
               new-val)
             val))
         (finally (.unlock lock)))))

(defn delay-with-ttl
  "Return a `delay`-like object that caches the result of invoking `(f)` for up to `ttl-ms` milliseconds. Once the TTL
  exceeds, the next deref will invoke `(f)` again."
  [ttl-ms f]
  (->DelayWithTTL ttl-ms f (atom [nil nil]) (ReentrantLock.)))
