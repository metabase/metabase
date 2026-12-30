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

(def ^:private subtraction-message
  (str "Don't subtract from a wall-clock reading. Use u/start-timer and u/since-ms for an in-process duration,"
       " u/since-ms-wall-clock for one since a stored or outside wall-clock time, and (u/wallclock-ms-in (- ms))"
       " for an earlier timestamp."))

(def ^:private addition-message
  (str "Don't add to a wall-clock reading. Use u/deadline-in for a timeout or cooldown this process checks,"
       " and u/wallclock-ms-in for a time that leaves the process, such as a stored or sent expiry."))

(defn- report!
  [node message]
  (api/reg-finding!
   (assoc (meta node)
          :message message
          :type    :metabase/discourage-wall-clock-arithmetic
          :level   :warning)))

;; One hook per operator: Kondo calls each for the resolved var, so `clojure.core/+` or a renamed `+` is caught too.

(defn discourage-wall-clock-subtraction
  "Flag `(- (u/now-epoch-ms) x)`.
  The time left until a wall-clock time, `(- x (u/now-epoch-ms))`, and a lone negation are not flagged."
  [{:keys [node]}]
  (let [[_ & args] (:children node)]
    (when (and (next args) (wall-clock-reading? (first args)))
      (report! node subtraction-message))))

(defn discourage-wall-clock-addition
  "Flag `(+ (u/now-epoch-ms) x)`, with the reading in any place."
  [{:keys [node]}]
  (let [[_ & args] (:children node)]
    (when (and (next args) (some wall-clock-reading? args))
      (report! node addition-message))))
