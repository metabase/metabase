(ns metabase-enterprise.dependencies.models.analysis-finding
  (:require
   [metabase-enterprise.dependencies.db :as dependencies.db]
   [metabase-enterprise.dependencies.dependency-types :as deps.dependency-types]
   [metabase-enterprise.dependencies.models.analysis-finding-error :as deps.analysis-finding-error]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.dependencies.core :as dependencies]
   [metabase.lib.schema.validate :as lib.schema.validate]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/AnalysisFinding [_model] :analysis_finding)

(derive :model/AnalysisFinding :metabase/model)
(derive :model/AnalysisFinding :hook/worktree-id)

(t2/deftransforms :model/AnalysisFinding
  {:entity_type mi/transform-keyword})

(t2/define-before-insert :model/AnalysisFinding
  [finding]
  (merge {:analyzed_at (mi/now)} finding))

(t2/define-before-update :model/AnalysisFinding
  [finding]
  (let [changes (t2/changes finding)]
    (cond-> finding
      (and (contains? changes :result) (not (contains? changes :analyzed_at)))
      (assoc :analyzed_at (mi/now)))))

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *current-analysis-finding-version*
  "Current version of the query validation logic.
  This should be incremented when the analysis logic changes.
  The background task will re-analyze anything with out-of-date analyses.

  This generally shouldn't be rebound in real code, but making it dynamic is convenient for testing.

  Version history:
  - 3: Initial version
  - 4: Disable naive sql validation
  - 5: Added source entity tracking in analysis_finding_error table
  - 6: Removed validate prefix from error_type in analysis_finding_error
  - 7: Only mark inactive (not missing) field refs in :fields as soft (GHY-3157)
  - 8: Flag MBQL queries whose source-table is missing/inactive (e.g. dropped during sync)
  - 9: Native SQL: a join in parentheses yields its tables' columns, `FROM (a)` reads `a`, and the name after a lock's
       `OF` is not a table
  - 10: Native SQL: the table an INSERT, UPDATE, DELETE or MERGE writes is not taken for a CTE of its name, except in
        T-SQL and MySQL, and CTE names are matched as the dialect matches them"
  10)

(mu/defn analysis-version :- pos-int?
  "The version of the analysis of the entities of `entity-type`: the `:analysis-version` of its spec, or
  [[*current-analysis-finding-version*]] when it has none."
  [entity-type :- ::deps.dependency-types/dependency-types]
  (if-let [version (:analysis-version (dependencies/entity-spec entity-type))]
    (version)
    *current-analysis-finding-version*))

(mu/defn- error->finding-error-row :- ::deps.analysis-finding-error/error-input
  "Convert an error from lib/find-bad-refs-with-source to a row for analysis_finding_error table.
   We use `:message` for the error detail if there was an `validation-exception-error`."
  [error :- ::lib.schema.validate/error-with-source]
  ;; source_entity_id is an integer column; a non-integer id would fail the insert and roll back the whole analysis.
  ;; `mu/defn` doesn't validate input in prod, so one can get here.
  (let [source? (pos-int? (:source-entity-id error))]
    {:error-type          (:type error)
     ;; error-detail cannot be longer than 254
     :error-detail        (some-> (or (:name error) (:message error)) (u/truncate 254))
     :source-entity-type  (when source? (:source-entity-type error))
     :source-entity-id    (when source? (:source-entity-id error))}))

(def ^:private FindingDetails
  "The errors an analysis found, as `lib/find-bad-refs-with-source` returns them."
  [:maybe [:set ::lib.schema.validate/error-with-source]])

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn upsert-analyses!
  "Given the `result` and `finding-details` that `id->analysis` maps the ids of entities of `entity-type` to, upsert
  the AnalysisFindings and replace their errors, for all of them together."
  [entity-type  :- :keyword
   id->analysis :- [:map-of ms/PositiveInt [:map {:closed true}
                                            [:result          :boolean]
                                            [:finding-details FindingDetails]]]]
  (t2/with-transaction [_conn]
    (dependencies.db/upsert-findings! entity-type (update-vals id->analysis :result))
    (deps.analysis-finding-error/replace-errors-for-entities!
     entity-type
     (update-vals id->analysis #(mapv error->finding-error-row (:finding-details %))))))

(mu/defn delete-analysis-findings!
  "Delete the AnalysisFindings of the entities `entity-type` `entity-ids`, returning the number deleted."
  [entity-type :- ::deps.dependency-types/dependency-types
   entity-ids  :- [:sequential ms/PositiveInt]]
  (dependencies.db/delete-analysis-findings! entity-type entity-ids))

(mu/defn upsert-analysis!
  "Given the details of an AnalysisFinding row, upsert the data into the actual db.
   Also writes individual errors to the analysis_finding_error table with source information."
  [entity-type     :- :keyword
   entity-id       :- ms/PositiveInt
   result          :- :boolean
   finding-details :- FindingDetails]
  (upsert-analyses! entity-type {entity-id {:result result :finding-details finding-details}}))

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/AnalysisFinding [_model]
  {:skip? true})

(defmethod serialization.spec/spec :model/AnalysisFinding [_model]
  nil)
