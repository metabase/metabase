(ns metabase.models.schema
  "What the Malli schemas of models share."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mu/defn map-of
  "A closed `:map` schema of the entries of `properties`, the map from each property of a model to its schema. The
  `required` ones can't be nil, the `optional` ones can be missing or nil, and the `non-nil` ones can be missing but not
  nil."
  [properties                          :- :map
   {:keys [required optional non-nil]} :- [:map
                                           [:required {:optional true} [:sequential :keyword]]
                                           [:optional {:optional true} [:sequential :keyword]]
                                           [:non-nil  {:optional true} [:sequential :keyword]]]]
  (let [schema (fn [k]
                 (or (get properties k)
                     (throw (ex-info (str "No such property: " k) {:key k}))))]
    (-> [:map {:closed true}]
        (into (for [k required] [k (schema k)]))
        (into (for [k non-nil] [k {:optional true} (schema k)]))
        (into (for [k optional] [k {:optional true} [:maybe (schema k)]])))))

(defn- normalize-external-meta
  "The `:serdes/meta` of a serialized entity, from the full path of an older export: its containers, outermost first,
  then the entity itself, each with its id."
  [path]
  (cond-> path
    (sequential? path) (-> peek (select-keys [:model]) vector)))

(mr/def ::external-meta
  "The `:serdes/meta` of a serialized entity, which names its model."
  [:tuple {:decode/normalize normalize-external-meta}
   [:map {:closed true}
    [:model :string]]])

(mr/def ::external-date
  "A timestamp as serialization exports it, or as ingestion parses it back from an `_at` key."
  [:or :string ms/TemporalInstant])
