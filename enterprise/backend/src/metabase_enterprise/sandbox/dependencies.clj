(ns metabase-enterprise.sandbox.dependencies
  "The functions of the dependencies spec of a Sandbox."
  (:require
   [metabase.dependencies.core :as dependencies]
   [metabase.lib-be.core :as lib-be]))

(set! *warn-on-reflection* true)

(defn- sandbox-query
  "The normalized sandbox query of `sandbox`, or nil."
  [{query :dataset_query}]
  (when (seq query)
    (lib-be/normalize-query query)))

(defn hydrate
  "The Sandboxes `sandboxes` with the dependencies of their native sandbox queries."
  [sandboxes]
  (dependencies/with-native-dependencies sandboxes sandbox-query))

(defn dependencies
  "The dependencies of the hydrated `sandbox`: what its sandbox query reads."
  [sandbox]
  (if-let [query (sandbox-query sandbox)]
    (dependencies/query-dependencies sandbox query)
    {}))
