(ns hooks.metabase.util.recognitum.malli
  (:require
   [clj-kondo.hooks-api :as api]
   [hooks.clojure.core.def :as core.def]))

(defn- split-fields
  "The field nodes of a field vector with each `:- schema` removed, and the schema nodes."
  [field-nodes]
  (loop [[x & more] field-nodes, fields [], schemas []]
    (cond
      (nil? x)
      [fields schemas]

      (and (api/keyword-node? (first more)) (= :- (api/sexpr (first more))))
      (recur (nnext more) (conj fields x) (cond-> schemas (second more) (conj (second more))))

      :else
      (recur more (conj fields x) schemas))))

(defn defproven
  "Rewrite the form as `recognitum.core/defproven` without the field schemas, for recognitum's own hook, and keep
  those as sibling forms so that clj-kondo analyzes them."
  [{:keys [node]}]
  (let [[_macro type-name fields-node & clauses] (:children node)
        [fields schemas]                         (split-fields (:children fields-node))]
    {:node (with-meta
            (api/list-node
             (list* (api/token-node 'do)
                    (with-meta
                     (api/list-node
                      (list* (api/token-node 'recognitum.core/defproven)
                             type-name
                             (with-meta (api/vector-node fields) (meta fields-node))
                             clauses))
                     (meta node))
                    schemas))
            (meta node))}))

(defn- proven-schema?
  "Whether the schema node `schema` names a recognitum type as the gate macro takes one: a class name, `T` or
  `a.b.T`, or `[:sequential T]`. A class name is an unqualified symbol whose last segment starts with a capital; Malli
  schemas held in vars, such as `ms/PositiveInt`, are qualified."
  [schema]
  (letfn [(class-name? [n]
            (and (api/token-node? n)
                 (let [s (api/sexpr n)]
                   (and (symbol? s)
                        (nil? (namespace s))
                        (re-find #"(?:^|\.)[A-Z][^.]*$" (name s))))))]
    (or (class-name? schema)
        (and (api/vector-node? schema)
             (let [[k t & more] (:children schema)]
               (and (api/keyword-node? k) (= :sequential (api/sexpr k)) t (empty? more) (class-name? t)))))))

(defn- param-vectors
  "The parameter vector nodes of the arities of a `defn` node."
  [node]
  (let [[_defn _name & more] (:children node)
        more                 (if (and (api/keyword-node? (first more)) (= :- (api/sexpr (first more))))
                               (nnext more)
                               more)
        body                 (drop-while #(not (or (api/vector-node? %) (api/list-node? %))) more)]
    (if (api/vector-node? (first body))
      [(first body)]
      (keep #(when (api/list-node? %) (first (:children %))) body))))

(defn gate?
  "Whether the `metabase.util.recognitum.malli/defn` node `node` has a parameter whose schema names a recognitum
  type."
  [node]
  (boolean (some (fn [params]
                   (some (fn [[marker schema]]
                           (and (api/keyword-node? marker) (= :- (api/sexpr marker)) (proven-schema? schema)))
                         (partition 2 1 (:children params))))
                 (param-vectors node))))

(defn gate-defn
  "Marks the body of a gate, a `metabase.util.recognitum.malli/defn` with a recognitum-typed parameter, with
  `[:context :metabase/gate]`, which [[hooks.metabase.toucan.proven-write/lint-write-call]] reads. The node is
  unchanged, so it is analyzed as `schema.core/defn`; like `mu/defn`, it gets the dynamic-var check."
  [{:keys [node] :as input}]
  (core.def/lint-dynamic input)
  (cond-> input
    (gate? node) (assoc-in [:context :metabase/gate] true)))
