(ns hooks.metabase.util.timing
  "Custom clj-kondo hooks for timing-related lint rules."
  (:require
   [clj-kondo.hooks-api :as api]
   [hooks.common]))

(def ^:private wall-clock-readers
  '#{metabase.util/now-epoch-ms metabase.util/now-epoch-seconds})

(defn- constant?
  "Whether `node` is a number literal, or arithmetic on number literals such as `(* 60 1000)`."
  [node]
  (let [sexpr (api/sexpr node)]
    (or (number? sexpr)
        (and (api/list-node? node)
             (contains? '#{* + - quot} (first sexpr))
             (every? constant? (rest (:children node)))))))

(defn- wall-clock-reading?
  "Whether `node` is a call, with no arguments, to [[wall-clock-readers]]."
  [node]
  (and (api/list-node? node)
       (= 1 (count (:children node)))
       (contains? wall-clock-readers (hooks.common/node->qualified-symbol (first (:children node))))))

(defn discourage-wall-clock-duration
  "Flag `(- (u/now-epoch-ms) x)` and `(- (u/now-epoch-seconds) x)` unless every `x` is a constant: that measures a
  duration on the wall clock, which can jump.
  Subtracting a constant builds an earlier timestamp, which is fine."
  [{:keys [node ns]}]
  (let [[_ first-arg & more] (:children node)]
    ;; `metabase.util` defines `since-ms-wall-clock`, the one sanctioned wall-clock duration
    (when (and (not= 'metabase.util ns)
               first-arg
               (seq more)
               (wall-clock-reading? first-arg)
               (not-every? constant? more))
      (api/reg-finding!
       (assoc (meta node)
              :message (str "Don't measure a duration on the wall clock."
                            " Use u/start-timer and u/since-ms for an in-process duration,"
                            " and u/since-ms-wall-clock for one since a stored or outside wall-clock time.")
              :type    :metabase/discourage-wall-clock-duration
              :level   :warning)))))
