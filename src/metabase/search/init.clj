(ns metabase.search.init
  "This is loaded for side effects on system launch."
  (:require
   [metabase.search.appdb.core]
   [metabase.search.appdb.metrics]
   [metabase.search.events]
   ;; registers the in-place engine's models and results, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.engine]
   ;; registers the in-place engine's support check and term handling, until the engine is removed (BOT-2874)
   ^{:clj-kondo/ignore [:deprecated-namespace]}
   [metabase.search.in-place.legacy]
   [metabase.search.models.search-index-metadata]
   [metabase.search.semantic.core]
   [metabase.search.settings]
   [metabase.search.task.search-index]))
