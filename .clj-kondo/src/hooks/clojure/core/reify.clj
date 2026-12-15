(ns hooks.clojure.core.reify
  (:require
   [clj-kondo.hooks-api :as hooks]))

(def ^:private thread-factory-symbols
  '#{ThreadFactory java.util.concurrent.ThreadFactory})

(defn lint-reify
  "Report a `reify` of `ThreadFactory`, which `metabase.util/thread-factory` replaces."
  [{:keys [node]}]
  (when (some #(and (hooks/token-node? %) (thread-factory-symbols (hooks/sexpr %)))
              (rest (:children node)))
    (hooks/reg-finding!
     (assoc (meta node)
            :message "Use metabase.util/thread-factory instead of reifying ThreadFactory. [:metabase/discourage-thread-factory]"
            :type    :metabase/discourage-thread-factory)))
  {:node node})
