(ns metabase.util.log.throttle
  "Runtime support for [[metabase.util.log/throttle]]. Kept separate from `metabase.util.log` so the
  state and decision logic can be shared by both the CLJ and CLJS expansions of the macro (mirroring
  `metabase.util.log.capture`).
  [[metabase.util.experiment]] throttles its candidate runs with [[allow?]] too, under its own keys.")

(defonce ^{:doc "Map of throttle key -> the [[now-ms]] reading when it last fired.
  Bounded by the number of call sites and experiment names."}
  state
  (atom {}))

(defn- now-ms
  "A monotonic clock reading in milliseconds, unaffected by wall-clock changes.
  Only differences between readings mean anything: the origin is arbitrary, and can be negative on the JVM.
  In a JS runtime without `performance`, such as static viz's GraalJS context, it reads the wall clock instead."
  ^long []
  #?(:clj  (quot (System/nanoTime) 1000000)
     ;; static viz's GraalJS context has no `performance`, so it falls back to the wall clock
     :cljs (if (exists? js/performance) (js/performance.now) (js/Date.now))))

(defn- elapsed?
  "Whether `interval-ms` has passed since `fired-at`, a [[now-ms]] reading, at `now`.
  True for a key that never fired."
  [fired-at ^long now ^long interval-ms]
  (or (nil? fired-at)
      (>= (- now #?(:clj  (long fired-at)
                    :cljs fired-at))
          interval-ms)))

(defn allow?
  "Return `true` (and record the current time against `k`) if `k` has not fired within the last
  `interval-ms`, otherwise `false`. Thread-safe; at most one caller per interval is allowed through.

  Optimized for the throttled (suppressed) case, which dominates on the hot paths this is meant for: that
  path is a lock-free read of `state` plus a map lookup — no CAS, no allocation. The atomic `swap!` runs
  only when the window has actually elapsed (≈ once per `interval-ms` per key), with a double-check inside
  to keep it race-correct."
  [k ^long interval-ms]
  (let [now (now-ms)]
    (if-not (elapsed? (get @state k) now interval-ms)
      ;; fast path: still within the window — no write, no allocation
      false
      ;; slow path: window elapsed; try to claim the slot.
      (let [[old _] (swap-vals! state (fn [m]
                                        (if (elapsed? (get m k) now interval-ms)
                                          (assoc m k now)
                                          m)))]
        (elapsed? (get old k) now interval-ms)))))
