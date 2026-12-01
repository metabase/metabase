(ns metabase-enterprise.data-testing.models.data-test-run
  (:require
   [malli.core :as mc]
   [malli.transform :as mtx]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as app-db]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.default-fields :as t2.default-fields]))

(methodical/defmethod t2/table-name :model/DataTestRun [_model] :data_test_run)

(derive :model/DataTestRun :metabase/model)
(derive :model/DataTestRun :hook/worktree-id)

(t2.default-fields/define-default-fields :model/DataTestRun
  data-testing.db/run-columns)

(defn- stored-result-decoder
  "A function from a stored result as it reads from JSON, with every map key a keyword, to the result as the run
  reported it: keywords where the schema has them, and the keys of rows and tables as strings."
  []
  (mr/cached ::stored-result-decoder
             ::data-testing.schema/stored-run-result
             #(mc/decoder ::data-testing.schema/stored-run-result
                          (mtx/transformer mtx/json-transformer {:name :normalize}))))

(def ^:private max-stored-string-length
  "How many characters of any one string of a result are stored. A cell or a message can be as long as the warehouse
  makes it."
  1000)

(def ^:private max-stored-result-length
  "How many characters of JSON a stored result may take. A larger result is not stored."
  1000000)

(defn- shortened
  "`x` with every string value in it cut to [[max-stored-string-length]]. Map keys stay whole."
  [x]
  (cond
    (string? x)     (if (> (count x) max-stored-string-length)
                      (str (subs x 0 max-stored-string-length) "…")
                      x)
    (map? x)        (update-vals x shortened)
    (sequential? x) (mapv shortened x)
    :else           x))

(defn- without-rows
  "`result` with the rows of each expectation left out and counted in its `:truncated`, so that what remains is still
  a result: every status, the columns and the row counts."
  [result]
  (letfn [(expectation-without-rows [expectation]
            (let [dropped (transduce (map #(count (get expectation %))) + 0 [:extra-rows :missing-rows :sample])]
              (cond-> (reduce (fn [expectation k]
                                (cond-> expectation
                                  (contains? expectation k) (assoc k [])))
                              expectation
                              [:extra-rows :missing-rows :sample :cell-mismatches])
                (contains? expectation :truncated) (update :truncated + dropped))))]
    (cond-> result
      (:expectations result) (update :expectations #(mapv expectation-without-rows %)))))

(defn- result-in
  "The JSON to store for `result`, with its long strings cut. A result that is still too large is stored without its
  rows, and not at all, as nil, when that is too large as well."
  [result]
  (let [result (shortened result)
        json   (mi/json-in result)]
    (if (<= (count json) max-stored-result-length)
      json
      (let [smaller (mi/json-in (without-rows result))]
        (if (<= (count smaller) max-stored-result-length)
          (do
            (log/warnf "Storing the result of a test run without its rows: %d characters of JSON" (count json))
            smaller)
          (log/warnf "Not storing the result of a test run: %d characters of JSON" (count smaller)))))))

(defn- result-out
  "The stored result read from the JSON `s`, or nil when it is not one this version can read."
  [s]
  (try
    (when-let [result (mi/json-out-with-keywordization s)]
      (let [decoded ((stored-result-decoder) result)]
        (if (mr/validate ::data-testing.schema/stored-run-result decoded)
          decoded
          (log/warn "Ignoring a data_test_run.result that is not a stored run result"))))
    (catch Exception e
      (log/warnf "Ignoring a data_test_run.result that cannot be read: %s" (ex-message e)))))

(t2/deftransforms :model/DataTestRun
  {:status    mi/transform-keyword
   :test_type mi/transform-keyword
   :result    {:in result-in :out result-out}})

(defn with-initiated-by-users
  "`runs`, each with the user whose id is its `:initiated_by`, or nil, under `:initiated_by_user`."
  [runs]
  (let [user-ids (into #{} (keep :initiated_by) runs)
        id->user (when (seq user-ids) (data-testing.db/users-by-id user-ids))]
    (for [run runs]
      (assoc run :initiated_by_user (get id->user (:initiated_by run))))))

(methodical/defmethod t2/batched-hydrate [:model/DataTestRun :initiated_by_user]
  "Add the user who started each run, or nil."
  [_model _k runs]
  (with-initiated-by-users runs))

;;; ---------------------------------------------------- Writes ------------------------------------------------------

(mu/defn start-data-test-run! :- ::data-testing.schema/data-test-run
  "Insert a started DataTestRun of the `test-type` test `test-id`, started by the user `initiated-by`, and return it."
  [test-type    :- ::data-testing.schema/test-type
   test-id      :- ms/PositiveInt
   initiated-by :- [:maybe ::lib.schema.id/user]]
  (data-testing.db/insert-test-run! test-type test-id initiated-by))

(mu/defn finish-data-test-run! :- :int
  "Set `status`, the end time and the stored `result` of the DataTestRun `run-id` if it is still started, returning the
  number of rows updated."
  [run-id :- ms/PositiveInt
   status :- ::data-testing.schema/run-status
   result :- [:maybe ::data-testing.schema/stored-run-result]]
  (data-testing.db/finish-started-test-run! run-id status result))

(mu/defn clear-results-of-runs! :- :nil
  "Set the stored result of the DataTestRuns with `ids` to nil.

  Not an `update-batched!`, which reads the rows it updates: here those are the stored results being cleared for
  their size."
  [ids :- [:sequential ms/PositiveInt]]
  (when (seq ids)
    (data-testing.db/clear-test-run-results! (vec ids)))
  nil)

(mu/defn delete-data-test-runs! :- :nil
  "Delete the DataTestRuns with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (app-db/delete-batched! :model/DataTestRun ids {}))

(mu/defn clear-test-ids-of-runs!
  "Set the test id of the runs of the `test-type` tests with `test-ids` to nil, so that no run names a test after it is
  deleted."
  [test-type :- ::data-testing.schema/test-type
   test-ids  :- [:sequential ms/PositiveInt]]
  (when (seq test-ids)
    (data-testing.db/clear-test-ids-of-runs! test-type (vec test-ids)))
  nil)

;;; ----------------------------------------------------- Specs ------------------------------------------------------

(defmethod app-db-copy/spec :model/DataTestRun [_model]
  {:skip? false})
