(ns metabase-enterprise.search.semantic.models.token-tracking
  (:require
   [metabase-enterprise.search.semantic.db :as semantic-search.db]
   [metabase.analytics-interface.core :as analytics]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(derive :model/SemanticSearchTokenTracking :metabase/model)

(methodical/defmethod t2/table-name :model/SemanticSearchTokenTracking [_model] :semantic_search_token_tracking)

(t2/deftransforms :model/SemanticSearchTokenTracking
  {:request_type mi/transform-keyword})

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn record-tokens
  "Records `total-tokens` used by `model` for `request-type`.
  A failed insert is logged and counted in `:metabase-search/semantic-token-tracking-failures` instead of thrown.
  An interruption still propagates."
  [model        :- [:maybe :string]
   request-type :- [:maybe [:or :keyword :string]]
   total-tokens :- [:maybe :int]]
  (try
    (semantic-search.db/insert-token-tracking! {:model_name   model
                                                :request_type request-type
                                                :total_tokens total-tokens})
    (catch InterruptedException e
      (throw e))
    ;; The row only accounts for an embedding call that already succeeded, so a failed insert must not fail the
    ;; search or indexing batch that made the call. Failing it would not save the row, and a retried batch pays
    ;; for the same tokens again.
    (catch Exception e
      (analytics/inc! :metabase-search/semantic-token-tracking-failures {:model model})
      (log/warnf e "Failed to record %s tokens for embedding model %s" total-tokens model))))

(mu/defn delete-token-tracking-for-cleanup!
  "Delete the SemanticSearchTokenTracking rows created before `cutoff`."
  [cutoff :- ms/TemporalInstant]
  (semantic-search.db/delete-token-tracking-for-cleanup! cutoff))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/SemanticSearchTokenTracking [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/SemanticSearchTokenTracking [_model]
  nil)
