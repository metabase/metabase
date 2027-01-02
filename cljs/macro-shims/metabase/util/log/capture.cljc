(ns metabase.util.log.capture
  "Pure-Clojure compile-time macro shim for `cljs_ts` (`:macro-paths`).
  Matches the runtime expansion of [[metabase.util.log.capture]].")

(def ^:private level->int
  {:explode 0
   :fatal   1
   :error   2
   :warn    3
   :info    4
   :debug   5
   :trace   6
   :whisper 7})

(defn- valid-level-int
  "Returns the integer threshold for `level`, or throws if `level` is not a supported log level keyword."
  [level]
  (if-some [level-int (get level->int level)]
    level-int
    (throw (ex-info (str "Invalid log capture level: " (pr-str level))
                    {::level level, ::valid-levels (keys level->int)}))))

(defn- namespace-level-pair
  "Returns `[namespace-str level-int]` for `ns-level`, throwing `ExceptionInfo` on invalid shapes or unknown levels."
  [ns-level]
  ;; Validates binding specs directly in pure Clojure to avoid loading `clojure.spec.alpha/conform` at expand time.
  (cond
    (keyword? ns-level)
    ["metabase" (valid-level-int ns-level)]

    (or (symbol? ns-level) (string? ns-level))
    [(str ns-level) (valid-level-int :trace)]

    (and (sequential? ns-level)
         (= 2 (count ns-level))
         (not= 'quote (first ns-level))
         (or (symbol? (first ns-level)) (string? (first ns-level))))
    [(str (first ns-level)) (valid-level-int (second ns-level))]

    :else
    (throw (ex-info (str "Invalid log capture binding spec: " (pr-str ns-level))
                    {::ns-level ns-level}))))

(defmacro with-log-messages-for-level
  "Captures log messages while executing `body`, returning the value of `body`.

  `bindings` is a non-empty even-length sequential collection of alternating `[messages-fn-sym spec ...]` pairs,
  where each `spec` is one of:
  - a log level keyword (captures the `\"metabase\"` namespace at that level),
  - a namespace symbol or string (captures that namespace at `:trace`), or
  - a 2-element sequence `[namespace-sym-or-str level-kw]`.

  Each `messages-fn-sym` is bound to a zero-arity function returning the captured messages vector.
  Throws `ExceptionInfo` at macro-expansion time if `bindings` or any log level is invalid."
  [bindings & body]
  (when-not (and (sequential? bindings) (seq bindings) (even? (count bindings)))
    (throw (ex-info "with-log-messages-for-level requires a non-empty even-length binding sequence"
                    {::bindings bindings})))
  (when-not (seq body)
    (throw (ex-info "with-log-messages-for-level requires at least one body form"
                    {::bindings bindings})))
  (reduce
   (fn [form [messages-fn-binding ns-level]]
     (when-not (symbol? messages-fn-binding)
       (throw (ex-info (str "Log capture binding name must be a symbol: " (pr-str messages-fn-binding))
                       {::binding messages-fn-binding})))
     (let [[ns-str level-int] (namespace-level-pair ns-level)]
       `(metabase.util.log.capture/do-with-log-messages-for-level
         ~ns-str
         ~level-int
         (fn [~messages-fn-binding] ~form))))
   `(do ~@body)
   (partition 2 bindings)))

(defmacro capture-logp
  "Macro expansion for capturing [[metabase.util.log/logp]] messages when a capture handler is active.
  Throws `ExceptionInfo` at macro-expansion time if `level` is not a supported log level keyword."
  [namespace-str level & args]
  (let [level-int (valid-level-int level)]
    `(when-let [f# (metabase.util.log.capture/*capture-logs-fn* ~namespace-str ~level-int)]
       (metabase.util.log.capture/capture-logp! f# ~@args))))

(defmacro capture-logf
  "Macro expansion for capturing [[metabase.util.log/logf]] messages when a capture handler is active.
  Throws `ExceptionInfo` at macro-expansion time if `level` is not a supported log level keyword."
  [namespace-str level & args]
  (let [level-int (valid-level-int level)]
    `(when-let [f# (metabase.util.log.capture/*capture-logs-fn* ~namespace-str ~level-int)]
       (metabase.util.log.capture/capture-logf! f# ~@args))))
