(ns hooks.metabase.util.malli.defn
  "Hook for `mu/defn`. It runs the dynamic-var check of every def-like form, and `:metabase/mu-defn-schemas`: a public
  `mu/defn` must give a schema for its result (`:-` after the name) and for each argument (`:-` after the binding).

  `:metabase/mu-defn-schemas` has no level in the top-level `:linters`, so it is off. A namespace group turns it on in
  `:config-in-ns` of `.clj-kondo/config.edn`, for code whose public functions must all state their contract."
  (:require
   [clj-kondo.hooks-api :as hooks]
   [hooks.clojure.core.def :as def]
   [hooks.common :as common]))

(defn- schema-marker? [node]
  (and (hooks/keyword-node? node)
       (= :- (hooks/sexpr node))))

(defn- finding! [node message]
  (hooks/reg-finding!
   (assoc (meta node)
          :message (str message " [:metabase/mu-defn-schemas]")
          :type    :metabase/mu-defn-schemas)))

(defn- check-arg-schemas!
  "Report each binding of `args-node`, an argument vector, that is not followed by `:- schema`."
  [args-node]
  (loop [[arg & more :as nodes] (:children args-node)]
    (when (seq nodes)
      (cond
        (and (hooks/token-node? arg) (= '& (hooks/sexpr arg))) (recur more)
        (schema-marker? (first more))                         (recur (drop 2 more))
        :else                                                 (do (finding! arg "Give this argument a schema: `arg :- schema`.")
                                                                  (recur more))))))

(defn- arg-vectors
  "The argument vectors of a `mu/defn` form, from `forms`, the forms after its name and result schema: one for a
  single arity, one per arity otherwise."
  [forms]
  (let [[first-form :as body] (remove #(or (hooks/string-node? %) (hooks/map-node? %)) forms)]
    (if (hooks/vector-node? first-form)
      [first-form]
      (keep #(when (hooks/list-node? %) (first (:children %))) body))))

(defn- check-schemas!
  "Report a public `mu/defn` with no result schema, and each of its arguments with no schema."
  [node]
  (let [[_head name-node & more] (:children node)]
    (when-not (def/var-flag? node name-node :private)
      (let [result-schema? (schema-marker? (first more))]
        (when-not result-schema?
          (finding! name-node "Give this public function a result schema: `(mu/defn f :- schema ...)`."))
        (run! check-arg-schemas! (arg-vectors (cond->> more result-schema? (drop 2))))))))

(defn lint-defn
  "Hook for `mu/defn`: the dynamic-var check and, where it is on, `:metabase/mu-defn-schemas`. Leaves the node
  unchanged."
  [{:keys [node config] :as x}]
  (def/lint-dynamic x)
  (when (common/linter-on? config :metabase/mu-defn-schemas)
    (check-schemas! node))
  nil)
