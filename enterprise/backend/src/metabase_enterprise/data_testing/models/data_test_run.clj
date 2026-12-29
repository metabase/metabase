(ns metabase-enterprise.data-testing.models.data-test-run
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.string :as u.str]
   [methodical.core :as methodical]
   [toucan2.core :as t2]
   [toucan2.tools.default-fields :as t2.default-fields]))

(methodical/defmethod t2/table-name :model/DataTestRun [_model] :data_test_run)

(derive :model/DataTestRun :metabase/model)
(derive :model/DataTestRun :hook/worktree-id)

(t2.default-fields/define-default-fields :model/DataTestRun
  data-testing.db/run-columns)

(def ^:private max-stored-string-length
  "How many characters of any one string of a result are stored."
  1000)

(def ^:private max-stored-result-length
  "How many characters of JSON a stored result may take."
  1000000)

(defn- shortened
  "`x` with every string value cut to [[max-stored-string-length]]."
  [x]
  (cond
    (string? x)     (u.str/elide x max-stored-string-length)
    (map? x)        (update-vals x shortened)
    (sequential? x) (map shortened x)
    :else           x))

(defn- shortened-result
  "`result` with every string value cut to [[max-stored-string-length]], except the names of its expectations, which a
  page uses to find the expectation in its test."
  [result]
  (let [cut (shortened result)]
    (cond-> cut
      (and (map? result) (sequential? (:expectations result)))
      (assoc :expectations (mapv (fn [cut-expectation expectation]
                                   (cond-> cut-expectation
                                     (and (map? expectation) (contains? expectation :name))
                                     (assoc :name (:name expectation))))
                                 (:expectations cut)
                                 (:expectations result))))))

(defn- without-rows
  "`result` with the row lists and `:cell-mismatches` of each expectation emptied, and the rows left out added to its
  `:truncated`."
  [result]
  (letfn [(drop-rows [expectation]
            (let [dropped (transduce (map #(count (get expectation %))) + 0 [:extra-rows :missing-rows :sample])]
              (cond-> (reduce #(cond-> %1 (contains? %1 %2) (assoc %2 []))
                              expectation
                              [:extra-rows :missing-rows :sample :cell-mismatches])
                (contains? expectation :truncated) (update :truncated + dropped))))]
    (cond-> result
      (:expectations result) (update :expectations #(map drop-rows %)))))

(defn- json-within-limit [result]
  (let [result (shortened-result result)]
    (if (string? result)
      ;; mi/json-in accepts a string as already encoded.
      (when (<= (count result) max-stored-result-length) result)
      (json/encode-bounded result max-stored-result-length))))

(defn- result-in
  "The JSON to store for `result`: with long strings cut, without its rows if still too large, and nil if that is too
  large as well."
  [result]
  (or (json-within-limit result)
      (if-let [json (json-within-limit (without-rows result))]
        (do (log/warn "Data test result exceeded the storage limit. Omitted rows.")
            json)
        (log/warn "Data test result exceeded the storage limit without rows. Omitted result."))))

(def ^:private decode-result
  (:out (mi/transform-json-with-schema "data_test_run.result" ::data-testing.schema/stored-run-result)))

(defn- result-out
  "The stored result read from the JSON `s`, or nil when it is not one this version can read."
  [s]
  (when-let [result (decode-result s)]
    (if (mr/validate ::data-testing.schema/stored-run-result result)
      result
      (log/warn "Ignoring a data_test_run.result that is not a stored run result"))))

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
  "Insert a started DataTestRun of the `test-type` test `test-id`, started by `initiated-by` and reading `database-id`,
  and return it."
  [test-type    :- ::data-testing.schema/test-type
   test-id      :- ms/PositiveInt
   initiated-by :- [:maybe ::lib.schema.id/user]
   database-id  :- [:maybe ::lib.schema.id/database]]
  (data-testing.db/insert-test-run! test-type test-id initiated-by database-id))

(mu/defn finish-data-test-run! :- :int
  "Set `status`, the end time and the stored `result` of the DataTestRun `run-id` if it is still started, and return
  how many rows changed."
  [run-id :- ms/PositiveInt
   status :- ::data-testing.schema/run-status
   result :- [:maybe ::data-testing.schema/stored-run-result]]
  (data-testing.db/finish-started-test-run! run-id status result))

(mu/defn clear-results-of-runs! :- :int
  "Clear the stored results of the DataTestRuns with `ids` and return how many results were cleared."
  [ids :- [:sequential ms/PositiveInt]]
  (if (seq ids)
    ;; not `app-db/update-batched!`, which reads every row first, results included
    (data-testing.db/clear-test-run-results! (vec ids))
    0))

(mu/defn delete-data-test-runs! :- :int
  "Delete the DataTestRuns with `ids`, and return how many rows were deleted."
  [ids :- [:sequential ms/PositiveInt]]
  (if (seq ids)
    (data-testing.db/delete-test-runs! (vec ids))
    0))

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

(defmethod serialization.spec/spec :model/DataTestRun [_model]
  nil)
