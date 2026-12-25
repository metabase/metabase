(ns metabase.dependencies.core
  "The dependencies spec through which each model says how the dependency graph tracks it, the helpers its functions
  are built with, and the registry of the entities that the specs declare."
  (:require
   [metabase.dependencies.analysis]
   [metabase.dependencies.calculation]
   [metabase.dependencies.items]
   [metabase.dependencies.native]
   [metabase.dependencies.registry]
   [metabase.dependencies.schema]
   [metabase.dependencies.spec]
   [potemkin :as p]))

(comment
  metabase.dependencies.analysis/keep-me
  metabase.dependencies.calculation/keep-me
  metabase.dependencies.items/keep-me
  metabase.dependencies.native/keep-me
  metabase.dependencies.registry/keep-me
  metabase.dependencies.schema/keep-me
  metabase.dependencies.spec/keep-me)

(p/import-vars
 [metabase.dependencies.spec
  Spec
  spec]
 [metabase.dependencies.analysis
  query-errors
  query-returned-columns]
 [metabase.dependencies.calculation
  merge-dependencies
  parameters-dependencies
  query-dependencies
  row-value
  visualization-settings-dependencies
  with-native-dependencies
  with-row-values]
 [metabase.dependencies.native
  native-query-dependencies]
 [metabase.dependencies.registry
  entity-model
  entity-spec
  entity-types
  model-type
  type->model
  use-types])
