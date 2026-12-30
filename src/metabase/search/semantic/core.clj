(ns metabase.search.semantic.core
  (:require
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.search.deadline :as search.deadline]
   [metabase.search.engine :as search.engine]
   [metabase.search.ingestion :as search.ingestion]
   [metabase.util :as u]
   [metabase.util.log :as log]))

(defn- oss-semantic-search-error
  "Helper function to throw semantic search enterprise feature error."
  []
  (throw (ex-info "Semantic search is a premium feature and requires an enterprise license."
                  {:type :semantic-search-not-available})))

;; defenterprise functions that map directly to search.engine methods

(defenterprise supported?
  "Check if semantic search is supported on this instance."
  metabase-enterprise.search.semantic.core
  []
  false)

(defenterprise results
  "Execute a semantic search query and return results."
  metabase-enterprise.search.semantic.core
  [_search-ctx]
  (oss-semantic-search-error))

(defenterprise update-index!
  "Update the semantic search index with the given documents."
  metabase-enterprise.search.semantic.core
  [_document-reducible]
  (oss-semantic-search-error))

(defenterprise delete-from-index!
  "Delete documents from the semantic search index."
  metabase-enterprise.search.semantic.core
  [_model _ids]
  (oss-semantic-search-error))

(defenterprise init!
  "Initialize the semantic search index."
  metabase-enterprise.search.semantic.core
  [_searchable-documents _opts]
  (oss-semantic-search-error))

(defenterprise repair-index!
  "Brings the semantic search index into consistency with the provided document set.
  Does not promise a full reindex, but will add missing documents and remove stale ones."
  metabase-enterprise.search.semantic.core
  [_searchable-documents]
  (oss-semantic-search-error))

(defenterprise diagnose
  "Engine-owned diagnostic stages of the semantic search engine for one row, from `:missing-from-index` to
  `:candidate`. See [[metabase.search.engine/diagnose]]."
  metabase-enterprise.search.semantic.core
  [_search-ctx _expected-model _expected-id]
  (oss-semantic-search-error))

;; Search engine method implementations

(defmethod search.engine/supported-engine? :search.engine/semantic [_]
  (try
    (supported?)
    (catch Exception e
      (log/warnf "Semantic search engine not supported: %s" (ex-message e))
      false)))

(defmethod search.engine/dependencies :search.engine/semantic [_]
  [:search.engine/appdb])

(defmethod search.engine/results :search.engine/semantic
  [search-ctx]
  (results search-ctx))

(defmethod search.engine/model-set :search.engine/semantic
  [search-ctx]
  ;; The fallback engine, the app DB index, applies the permission filters. A semantic match does not need the search
  ;; terms, so they must not narrow the types.
  (search.engine/model-set (assoc search-ctx
                                  :search-engine (search.engine/fallback-engine :search.engine/semantic)
                                  :search-string nil)))

(defmethod search.engine/diagnose :search.engine/semantic
  [search-ctx expected-model expected-id]
  (diagnose search-ctx expected-model expected-id))

(defmethod search.engine/update! :search.engine/semantic
  [_ document-reducible]
  (try
    (update-index! document-reducible)
    (catch Exception e
      (log/errorf "Error updating semantic search engine: %s" (ex-message e))
      {})))

(defmethod search.engine/delete! :search.engine/semantic
  [_ model ids]
  (try
    (delete-from-index! model ids)
    (catch Exception e
      (log/errorf "Error deleting from semantic search engine: %s" (ex-message e))
      {})))

(defmethod search.engine/init! :search.engine/semantic
  [_ opts]
  (try
    (log/debug "Initializing semantic search engine")
    (u/prog1 (init! (search.ingestion/searchable-documents) opts)
      ;; Every write has committed, so the deadline no longer applies, unless it passed while they were running.
      (search.deadline/check!)
      (search.deadline/committed!))
    (catch Exception e
      (log/errorf "Error initializing semantic search engine: %s" (ex-message e))
      (throw e))))

(defmethod search.engine/reindex! :search.engine/semantic
  [_ _opts]
  (log/debug "reindex! is not supported for semantic search engine")
  nil)

(defmethod search.engine/reset-tracking! :search.engine/semantic [_]
  (log/debug "reset-tracking! is not supported for semantic search engine")
  nil)

(defmethod search.engine/sync-from-restored-db! :search.engine/semantic [_]
  ;; Semantic search index lives outside the appdb snapshot.
  ;; For now, fall back to reindex (which is already a no-op for this engine).
  ;; TODO: If semantic embeddings are serialized alongside snapshots in the future, optimize this.
  (search.engine/reindex! :search.engine/semantic {}))
