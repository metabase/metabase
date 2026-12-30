(ns metabase.util.timer-cache
  "A node-local cache of per-key timers, for throttling a write to at most once per window per key."
  (:require
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(mr/def ::cache
  [:fn {:error/message "a timer cache made by [[cache]]"} #(instance? clojure.lang.Atom %)])

(mu/defn cache :- ::cache
  "A new, empty timer cache. Values are opaque timers created by [[metabase.util/start-timer]]."
  []
  (atom {}))

(mu/defn record-if-due! :- :boolean
  "Atomically record that `k` is being handled now if `window-ms` has passed since it last was. Returns true when the
  caller should go ahead."
  [cache :- ::cache window-ms :- nat-int? k :- :string]
  (loop []
    (let [now     (u/start-timer)
          old-val @cache
          timer   (get old-val k)]
      (cond
        (and timer (<= (u/since-ms timer) window-ms))      false
        (compare-and-set! cache old-val (assoc old-val k now)) true
        ;; another key's write lost us the race; only a write of `k` itself throttles it
        :else                                                  (recur)))))

(mu/defn mark! :- :nil
  "Record that `k` was handled just now, whether or not it was due."
  [cache :- ::cache k :- :string]
  (swap! cache assoc k (u/start-timer))
  nil)

(mu/defn prune! :- :nil
  "Drop the keys whose timer has fallen outside `window-ms`."
  [cache :- ::cache window-ms :- nat-int?]
  (swap! cache
         (fn [m] (into {} (filter (fn [[_ timer]] (<= (u/since-ms timer) window-ms))) m)))
  nil)

(mu/defn clear! :- :nil
  "Empty `cache`, so every key comes due again."
  [cache :- ::cache]
  (reset! cache {})
  nil)
