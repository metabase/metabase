(ns metabase-enterprise.content-diagnostics.models.finding
  "Toucan model for `content_diagnostics_finding` — a detected problem for one entity, from one scan run.
  Scan-snapshot, latest-wins; a stamped `invalidated_at` evicts a superseded/invalidated finding from the
  served set (NULL = active)."
  (:require
   [metabase-enterprise.content-diagnostics.common :as common]
   [metabase-enterprise.content-diagnostics.db :as cd.db]
   [metabase-enterprise.content-diagnostics.schema :as cd.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/ContentDiagnosticsFinding [_model] :content_diagnostics_finding)

(doto :model/ContentDiagnosticsFinding
  (derive :metabase/model)
  (derive :hook/worktree-id))

(t2/deftransforms :model/ContentDiagnosticsFinding
  {:entity_type  mi/transform-keyword
   :finding_type mi/transform-keyword
   ;; nullable - card findings only
   :card_type    mi/transform-keyword
   :entity_kind  mi/transform-keyword
   :details      mi/transform-json})

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(def ^:private delete-batch-size
  "Rows per DELETE, so a backlog is cleared in short transactions rather than one long one."
  1000)

(mu/defn create-findings!
  "Insert the finding `rows` in one statement."
  [rows :- [:sequential ::cd.schema/finding.create]]
  (cd.db/insert-findings! rows))

(mu/defn delete-findings-for-cleanup! :- :int
  "Hard-delete every finding invalidated before `cutoff`, a batch at a time, and return the row count; an active
  finding needs no guard, as its `invalidated_at` is NULL and NULL < cutoff is never true."
  [cutoff :- ms/TemporalInstant]
  (loop [deleted 0]
    (let [n (long (cd.db/delete-invalidated-batch! cutoff delete-batch-size))]
      (if (< n delete-batch-size)
        (+ deleted n)
        (recur (+ deleted n))))))

(mu/defn invalidate-superseded!
  "Soft-invalidate (stamp `invalidated_at`, never delete) every still-active finding of `finding-types`
  from a *prior* scan. Entities the new scan re-flagged keep a newer active row; entities it no longer
  flags drop out of the active set. Filtering on `invalidated_at` NULL keeps this idempotent."
  [scan-id       :- :string
   finding-types :- [:set :keyword]]
  (when (seq finding-types)
    (cd.db/invalidate-superseded! scan-id finding-types)))

(mu/defn invalidate-for!
  "Soft-invalidate, in one statement, the active findings of the entities `entity-ids-by-type`, a map of entity type to
  ids, and of the archived collections `collection-ids` and the collection items currently in them."
  [entity-ids-by-type :- [:map-of :keyword [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]
   collection-ids     :- [:maybe [:or [:set ms/PositiveInt] [:sequential ms/PositiveInt]]]]
  (let [archived-types (conj (descendants common/hierarchy ::common/collection-item) :collection)
        clauses        (cond-> (into []
                                     (keep (fn [[entity-type ids]]
                                             (when (seq ids)
                                               [:and
                                                [:= :entity_type (name entity-type)]
                                                [:in :entity_id (vec ids)]])))
                                     entity-ids-by-type)
                         (seq collection-ids)
                         (into (common/entity-collection-clauses
                                archived-types
                                (fn [_etype coll-col] [:in coll-col (vec collection-ids)]))))]
    (when (seq clauses)
      (cd.db/invalidate-findings-where! [:and [:= :invalidated_at nil] (into [:or] clauses)]))))

(mu/defn invalidate-findings!
  "Soft-invalidate the still-active findings among `ids` in one transaction, a finding invalidated meanwhile keeping
  its first stamp, and return the set of `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (when (seq ids)
    (t2/with-transaction [_conn]
      (cd.db/invalidate-findings-by-ids! (vec ids))))
  (set ids))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/ContentDiagnosticsFinding [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/ContentDiagnosticsFinding [_model]
  nil)
