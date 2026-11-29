(ns metabase.sync.core
  "API namespace for the `sync` module. Sync is in charge of taking a connected Database and recording metadata about it
  -- Tables and Fields."
  (:require
   [metabase.sync.analyze]
   [metabase.sync.analyze.data-sensitivity]
   [metabase.sync.field-values]
   [metabase.sync.sync]
   [metabase.sync.sync-metadata]
   [metabase.sync.sync-metadata.conformance]
   [metabase.sync.sync-metadata.fields]
   [metabase.sync.sync-metadata.tables]
   [metabase.sync.task.sync-database]
   [metabase.sync.updates]
   [potemkin :as p]))

(comment
  metabase.sync.analyze/keep-me
  metabase.sync.analyze.data-sensitivity/keep-me
  metabase.sync.field-values/keep-me
  metabase.sync.sync/keep-me
  metabase.sync.sync-metadata/keep-me
  metabase.sync.sync-metadata.conformance/keep-me
  metabase.sync.sync-metadata.fields/keep-me
  metabase.sync.sync-metadata.tables/keep-me
  metabase.sync.task.sync-database/keep-me
  metabase.sync.updates/keep-me)

(p/import-vars
 [metabase.sync.analyze
  analyze-db!]
 [metabase.sync.analyze.data-sensitivity
  reset-data-sensitivity!
  scan-data-sensitivity!]
 [metabase.sync.field-values
  update-field-values!
  update-field-values-for-table!]
 [metabase.sync.sync
  refingerprint-field!
  start-initial-sync!
  sync-database!
  sync-new-table!
  sync-table!
  sync-tables-in-background!]
 [metabase.sync.sync-metadata
  sync-db-metadata!]
 [metabase.sync.sync-metadata.conformance
  presentation-columns
  set-field-shared!
  share-presentation!
  shared-field-scope]
 [metabase.sync.sync-metadata.fields
  sync-fields-for-table!]
 [metabase.sync.sync-metadata.tables
  create-table!]
 [metabase.sync.task.sync-database
  schedule-database-sync!]
 [metabase.sync.updates
  save-field-values-changes!
  update-fields!
  update-fields-by-id-unless-user-set!
  update-tables-unless-user-set!])
