(ns metabase.serialization.core
  "Serialization (SerDes): exporting the rows of models as entities and importing them back, in bulk.

  Terms:

  - model: a Toucan model, like `:model/Card`.
  - row: a row of a model as the store holds it, with database ids.
  - entity: the exported map of a row, holding references in place of its database ids.
  - entity id: the `entity_id` column of a row, `eid` for short.
  - reference: what an entity holds in place of a database id: the ref of the row it names, like an entity id, the
    `[db schema table]` of a Table, the `[db schema table field & nested]` of a Field, or the email of a User.
  - ref: the reference of a row, which finds it in a store (see [[metabase.serialization.protocol/select-by-refs]]).
  - parent, children: a row, and the rows of the models its spec's `:children` names that hold its primary key, which
    export nested in its entity and load with it.
  - spec: what an entity holds of a row of a model, column by column (see [[metabase.serialization.spec]]), with
    transforms like those of [[metabase.serialization.transform]].
  - store: what rows are read from and written to (see [[metabase.serialization.protocol/Store]]).
  - visit: `(visit model x)`, how a walk asks for the database id or reference `x` of a row of `model` to be
    resolved, which a batch does all at once (see [[metabase.serialization.resolve]]).
  - batch: the rows or entities processed together, up to [[batch-size]].
  - export: rows to entities, resolving database ids to references (see [[metabase.serialization.resolve]]).
  - import: entities to rows, resolving references to database ids and creating the Users, Databases, Tables and
    Fields the store lacks when asked to (see [[metabase.serialization.resolve]])."
  (:refer-clojure :exclude [import load])
  (:require
   [metabase.serialization.dependencies :as serialization.dependencies]
   [metabase.serialization.entity :as serialization.entity]
   [metabase.serialization.error :as serialization.error]
   [metabase.serialization.export :as serialization.export]
   [metabase.serialization.files :as serialization.files]
   [metabase.serialization.lint :as serialization.lint]
   [metabase.serialization.load :as serialization.load]
   [metabase.serialization.mbql :as serialization.mbql]
   [metabase.serialization.normalize :as serialization.normalize]
   [metabase.serialization.parameters :as serialization.parameters]
   [metabase.serialization.protocol :as protocol]
   [metabase.serialization.protocol.app-db :as protocol.app-db]
   [metabase.serialization.resolve :as resolve]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.serialization.storage :as serialization.storage]
   [metabase.serialization.transform :as serialization.transform]
   [metabase.serialization.util :as serialization.util]
   [metabase.serialization.visualization-settings :as serialization.viz]
   [metabase.serialization.writes :as serialization.writes]
   [metabase.util.malli.registry :as mr]
   [metabase.util.namespaces :as shared.ns]))

(mr/def ::store
  "A [[metabase.serialization.protocol/Store]]: what rows are read from and written to. The transforms of a spec take
  one as their first argument."
  [:fn {:error/message "a serialization store"} #(satisfies? protocol/Store %)])

(shared.ns/import-fns
 [serialization.dependencies
  export-dependencies
  export-escapes
  export-mbql-dependencies
  export-parameter-mappings-dependencies
  export-parameters-dependencies
  export-visualization-settings-dependencies
  import-dependencies
  import-escapes
  import-mbql-dependencies
  import-parameter-mappings-dependencies
  import-parameters-dependencies
  import-visualization-settings-dependencies
  walk-dependencies]
 [serialization.entity
  entity-ref
  check-entity
  external-entity
  key-of
  log-str
  model-of
  restore-identity]
 [serialization.export
  export
  export-batch
  row-keys
  with-export-transaction]
 [serialization.load
  after-load
  before-load
  import
  load
  load-all
  load-order
  loaded-entities
  local-rows
  with-import-transaction]
 [serialization.lint
  lint-all]
 [serialization.error
  duplicate-entity-error
  duplicate-entity-error?
  error-type
  load-error?
  missing-entity-error?
  read-error
  read-error?
  schema-error?]
 [serialization.writes
  delete!
  insert!
  insert-stub-users!
  update!]
 [serialization.files
  blob-id
  entity-file-path?
  entity-file-paths
  entity-yaml
  file-namer
  legal-top-level-paths
  parse-entity-yaml
  read-resources
  resolve-storage-paths
  resource-files
  serialization-sorted-map
  shared-top-level-paths
  slugify-name
  without-resources
  yaml-content
  yaml-file-path]
 [serialization.storage
  batch-storage-paths
  collection-namespace-folder
  resource-path-segments
  resource-path?
  resource-paths
  storable
  storage-default-collection-path
  storage-path-prefixes
  storage-paths]
 [serialization.mbql
  card-entity-id
  card-template-tag-export-rename
  card-template-tag-import-rename
  card-template-tag-renames
  export-mbql
  import-mbql
  mbql-transform
  recording-card-entity-ids
  serialized-query-source-table
  walk-export
  walk-export-clause
  walk-export-query-refs
  walk-export-template-tags
  walk-import
  walk-import-clause
  walk-import-query-refs
  walk-import-template-tags]
 [resolve
  collecting?
  export-in-bulk
  found-or-nil
  import-in-bulk
  visit-some]
 [protocol.app-db
  channel-rows-by-refs
  database-rows-by-refs
  dimension-rows-by-refs
  field-rows-by-refs
  field-user-settings-rows-by-refs
  field-values-rows-by-refs
  osi-ai-context-rows-by-refs
  rows-by-refs
  setting-rows-by-refs
  table-rows-by-refs
  table-user-settings-rows-by-refs]
 [serialization.normalize
  normalize-all]
 [serialization.parameters
  export-parameter-mappings
  export-parameters
  import-parameter-mappings
  import-parameters
  parameter-mappings-transform
  parameters-transform]
 [serialization.viz
  owned-entity-id
  export-visualization-settings
  import-visualization-settings
  import-visualizer-settings
  link-card-model->toucan-model
  visualization-settings-transform]
 [serialization.spec
  children
  columns
  copy-columns
  identity-columns
  parent
  spec
  spec-of
  transforms]
 [serialization.transform
  date-transform
  export-dates
  export-unchanged
  import-dates
  import-only-transform
  import-unchanged
  column-ids
  column-refs
  database-transform
  field-transform
  fk-transform
  table-transform
  user-transform])

(def batch-size
  "The number of rows, ids or entities that serialization queries or processes together."
  serialization.util/batch-size)

(def app-db-store
  "The store of the application database."
  protocol.app-db/store)
