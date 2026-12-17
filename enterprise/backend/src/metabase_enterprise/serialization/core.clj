(ns metabase-enterprise.serialization.core
  (:require
   [metabase-enterprise.serialization.archive]
   [metabase-enterprise.serialization.db]
   [metabase-enterprise.serialization.v2.extract]
   [metabase-enterprise.serialization.v2.ingest]
   [metabase-enterprise.serialization.v2.load]
   [metabase-enterprise.serialization.v2.select]
   [metabase-enterprise.serialization.v2.storage]
   [metabase-enterprise.serialization.v2.storage.files]
   [potemkin :as p]))

(comment
  metabase-enterprise.serialization.archive/keep-me
  metabase-enterprise.serialization.db/keep-me
  metabase-enterprise.serialization.v2.extract/keep-me
  metabase-enterprise.serialization.v2.ingest/keep-me
  metabase-enterprise.serialization.v2.load/keep-me
  metabase-enterprise.serialization.v2.select/keep-me
  metabase-enterprise.serialization.v2.storage/keep-me
  metabase-enterprise.serialization.v2.storage.files/keep-me)

(p/import-vars
 [metabase-enterprise.serialization.archive
  do-with-unpacked]
 [metabase-enterprise.serialization.db
  collection-subtree-ids]
 [metabase-enterprise.serialization.v2.extract
  export-ids
  make-targets-of-type
  extract]
 [metabase-enterprise.serialization.v2.ingest
  Ingestable
  ingest-yaml
  ingest-list
  ingest-many
  ingest-errors
  ingest-path
  ingested]
 [metabase-enterprise.serialization.v2.load
  load-metabase!]
 [metabase-enterprise.serialization.v2.select
  select-ids
  select-rows]
 [metabase-enterprise.serialization.v2.storage
  store!]
 [metabase-enterprise.serialization.v2.storage.files
  file-writer])
