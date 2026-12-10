(ns metabase-enterprise.dependencies.dependency-types
  (:require
   [metabase.dependencies.core :as dependencies]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(def dependency-types
  "The entity types of the dependency graph, the `:type`s that the dependencies specs of the models declare, which the
  API takes as parameters."
  #{:action :action-test :card :card-test :dashboard :data-app :document :measure :measure-test :sandbox :segment
    :segment-test :snippet :table :test-fixture :transform :transform-test})

(mr/def ::dependency-types
  (ms/enum-decode-keyword dependency-types))

(mr/def ::entity-id pos-int?)

(mu/defn use-types :- [:set ::dependency-types]
  "The types whose edges to an entity of `entity-type` count as uses of the entity in the list of unreferenced
  entities: those whose spec has no `:counts-as-use-of`, or names `entity-type` in it."
  [entity-type :- ::dependency-types]
  (into #{}
        (filter (fn [from-type]
                  (let [counted (:counts-as-use-of (dependencies/entity-spec from-type))]
                    (or (nil? counted) (contains? counted entity-type)))))
        dependency-types))
