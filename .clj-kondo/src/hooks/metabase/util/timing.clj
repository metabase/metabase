(ns hooks.metabase.util.timing
  "Custom clj-kondo hooks for timing-related lint rules."
  (:require
   [clj-kondo.hooks-api :as api]
   [hooks.common]))

(defn- wall-clock-reading?
  "Whether `node` is the call `(u/now-epoch-ms)`."
  [node]
  (and (api/list-node? node)
       (= 1 (count (:children node)))
       (= 'metabase.util/now-epoch-ms (hooks.common/node->qualified-symbol (first (:children node))))))

(defn- finding
  "The finding for `node`, a `+` or `-` that does arithmetic on a wall-clock reading, or nil."
  [node]
  (let [[op-node & args] (:children node)
        op               (api/sexpr op-node)]
    (cond
      ;; `(- x (u/now-epoch-ms))`, the time left until a wall-clock time `x`, and a lone negation are not flagged
      (and (= '- op) (next args) (wall-clock-reading? (first args)))
      (str "Don't measure a duration on the wall clock. Use u/start-timer and u/since-ms for an in-process duration,"
           " and u/since-ms-wall-clock for one since a stored or outside wall-clock time.")

      (and (= '+ op) (next args) (some wall-clock-reading? args))
      (str "Don't add to a wall-clock reading. Use u/deadline-in for a timeout or cooldown this process checks,"
           " and u/wallclock-ms-in for a time that leaves the process, such as a stored or sent expiry."))))

(defn discourage-wall-clock-arithmetic
  "Flag `(+ (u/now-epoch-ms) x)` and `(- (u/now-epoch-ms) x)`.
  Each has a helper that says whether the result stays in this process or leaves it."
  [{:keys [node]}]
  (when-let [message (finding node)]
    (api/reg-finding!
     (assoc (meta node)
            :message message
            :type    :metabase/discourage-wall-clock-arithmetic
            :level   :warning))))
