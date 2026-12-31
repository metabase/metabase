(ns hooks.metabase.util.recognitum.malli
  (:require
   [clj-kondo.hooks-api :as api]))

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
