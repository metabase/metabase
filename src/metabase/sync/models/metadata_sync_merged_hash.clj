(ns metabase.sync.models.metadata-sync-merged-hash
  "The hashes that a sender gave for the metadata that this instance, as a receiver, last merged into a Table: of its
  entry, of its links and of its stats. A missing hash means that the Table's metadata of that kind is not known to
  be the sender's."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.serialization.spec :as serialization.spec]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/MetadataSyncMergedHash [_model] :metadata_sync_merged_hash)

(derive :model/MetadataSyncMergedHash :metabase/model)

(methodical/defmethod t2/primary-keys :model/MetadataSyncMergedHash [_model] [:table_id])

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/MetadataSyncMergedHash [_model]
  ;; the Tables keep their ids, so the next metadata copy from the sender sends only what changed
  {:skip?    false
   :sequence false})

(defmethod serialization.spec/spec :model/MetadataSyncMergedHash [_model]
  nil)
