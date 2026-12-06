(ns metabase.collections.core
  "Main namespace for interacting with collections"
  (:require
   [metabase.collections.collection-items]
   [metabase.collections.create]
   [metabase.collections.db]
   [metabase.collections.models.collection]
   [metabase.collections.update]
   [metabase.collections.util]
   [potemkin :as p]))

(comment
  metabase.collections.collection-items/keep-me
  metabase.collections.create/keep-me
  metabase.collections.db/keep-me
  metabase.collections.models.collection/keep-me
  metabase.collections.update/keep-me
  metabase.collections.util/keep-me)

(p/import-vars
 [metabase.collections.collection-items
  annotate-here-below]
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
  default-allowed-namespaces]
 [metabase.collections.util
  annotate-dashboards
  present-collection
  with-effective-ancestors])
