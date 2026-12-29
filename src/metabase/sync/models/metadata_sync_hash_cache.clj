(ns metabase.sync.models.metadata-sync-hash-cache
  "The tables hash and the stats hash of a Table that this instance computed as a sender, with the change tokens they
  were computed from. A cache: a missing or stale row is computed again."
  (:require
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.serialization.spec :as serialization.spec]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/MetadataSyncHashCache [_model] :metadata_sync_hash_cache)

(derive :model/MetadataSyncHashCache :metabase/model)

(methodical/defmethod t2/primary-keys :model/MetadataSyncHashCache [_model] [:table_id])

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/MetadataSyncHashCache [_model]
  ;; a cache: the new app DB computes the hashes again
  {:skip? true})

(defmethod serialization.spec/spec :model/MetadataSyncHashCache [_model]
  nil)
