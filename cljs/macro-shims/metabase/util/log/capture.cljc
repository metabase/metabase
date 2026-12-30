(ns metabase.util.log.capture
  "Pure-Clojure compile-time macro shim for `cljs_ts` (`:macro-paths`).
  Avoids [[clojure.spec.alpha/conform]] at macro-expansion time while matching
  the runtime expansion of [[metabase.util.log.capture]].")

(def ^:private level->int
  {:explode 0
   :fatal   1
   :error   2
   :warn    3
   :info    4
   :debug   5
   :trace   6
   :whisper 7})

(defmacro with-log-messages-for-level
  "Capture log messages at a given level and namespace while executing `body`."
  [bindings & body]
  (reduce
   (fn [form [messages-fn-binding ns-level]]
     (let [[ns-str level] (cond
                            (sequential? ns-level) [(str (first ns-level)) (second ns-level)]
                            (keyword? ns-level)    ["metabase" ns-level]
                            :else                  [(str ns-level) :trace])]
       `(metabase.util.log.capture/do-with-log-messages-for-level
         ~ns-str
         ~(get level->int level)
         (fn [~messages-fn-binding] ~form))))
   `(do ~@body)
   (partition 2 bindings)))

(defmacro capture-logp
  "Macro expansion for capturing `logp` messages when a capture handler is active."
  [namespace-str level & args]
  `(when-let [f# (metabase.util.log.capture/*capture-logs-fn* ~namespace-str ~(get level->int level))]
     (metabase.util.log.capture/capture-logp! f# ~@args)))

(defmacro capture-logf
  "Macro expansion for capturing `logf` messages when a capture handler is active."
  [namespace-str level & args]
  `(when-let [f# (metabase.util.log.capture/*capture-logs-fn* ~namespace-str ~(get level->int level))]
     (metabase.util.log.capture/capture-logf! f# ~@args)))
