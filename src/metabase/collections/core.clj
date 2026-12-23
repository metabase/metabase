(ns metabase.collections.core
  "Main namespace for interacting with collections"
  (:require
   [metabase.collections.create]
   [metabase.collections.db]
   [metabase.collections.models.collection]
   [metabase.collections.update]
   [metabase.collections.util]
   [potemkin :as p]))

(comment
  metabase.collections.create/keep-me
  metabase.collections.db/keep-me
  metabase.collections.models.collection/keep-me
  metabase.collections.update/keep-me
  metabase.collections.util/keep-me)

(p/import-vars
 [metabase.collections.create
  create-collection!]
 [metabase.collections.update
  update-collection!]
 [metabase.collections.models.collection
  has-remote-synced-collection?
  clear-remote-synced-collection!
  create-library-collection!
  descendant-ids
  instance-analytics-collection-type
  library-collection
  library-collection-type
  library-entity-id
  library-collection-types
  library-data-collection-type
  library-metrics-collection-type
  location-path
  location-path->ids
  set-remote-synced!
  shared-tenant-collection?
  slugify
  transforms-ns
  trash-collection-id
  ensure-trash-collection!
  data-apps-ns
  data-actions-ns
  default-allowed-namespaces
  sandbox-questions-ns
  sandbox-questions-collection-id
  sandbox-questions-collection?
  sandbox-question-ids
  check-not-sandbox-questions
  not-sandbox-question-clause]
 [metabase.collections.util
  annotate-dashboards
  present-collection
  with-effective-ancestors])
