(ns metabase-enterprise.data-testing.models.measure-test
  "`:model/MeasureTest`: a saved test of one measure."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.dependencies :as data-testing.dependencies]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.serialization :as data-testing.serialization]
   [metabase-enterprise.data-testing.subject.measure :as data-testing.subject.measure]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.audit-app.core :as audit]
   [metabase.dependencies.core :as dependencies]
   [metabase.eid-translation.spec :as eid-translation]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.measures.core :as measures]
   [metabase.premium-features.core :refer [defenterprise]]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.revisions.core :as revisions]
   [metabase.serialization.core :as serialization]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/MeasureTest [_model] :measure_test)

(doto :model/MeasureTest
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id)
  (derive :hook/timestamped?)
  (derive ::data-testing.models/saved-test))

(methodical/defmethod t2/model-for-automagic-hydration [:model/MeasureTest :measure]
  [_original-model _k]
  :model/Measure)

(t2/deftransforms :model/MeasureTest
  {:now          data-testing.models/now-column
   :inputs       (data-testing.util/json-column ::data-testing.schema/inputs)
   :expectations (data-testing.util/json-column ::data-testing.schema/expectations)})

;;; -------------------------------------------------- Validation --------------------------------------------------

(mu/defn testable-measure :- [:maybe :map]
  "The Measure with `measure-id`, or nil when there is none. Throws a typed refusal when there is no query to test (see
  [[data-testing.subject.measure/check-testable]])."
  [measure-id :- ::lib.schema.id/measure]
  (doto (data-testing.db/measure measure-id)
    (data-testing.subject.measure/check-testable)))

(mu/defn validate-test :- :nil
  "Returns nil when a test of the Measure `measure-id` with the inputs, expectations and `now` of `definition` could
  run, and otherwise throws the typed refusal that a run would throw."
  [measure-id :- ::lib.schema.id/measure
   definition :- ::data-testing.runner/definition]
  (data-testing.runner/validate-test :measure (testable-measure measure-id) definition))

(defmethod data-testing.test-type/spec :measure [_test-type]
  {:model               :model/MeasureTest
   :subject-key         :measure_id
   :table-subject-model :model/Measure
   :run-topics          {:start   :event/measure-test-run-start
                         :timeout :event/measure-test-run-timeout}
   ;; A suite records a typed refusal of the subject as the member's refusal, for a caller who may run the test.
   :subject             #(testable-measure (:measure_id %))
   :untested            data-testing.db/untested-measures})

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(mu/defn create-measure-tests! :- [:sequential ::data-testing.schema/measure-test]
  "Insert the MeasureTests `rows` in one transaction, publishing their create event, and return the inserted tests,
  each row normalized and validated by the column transforms of the model."
  ([rows :- [:sequential ::data-testing.schema/measure-test.create]]
   (create-measure-tests! rows nil))
  ([rows :- [:sequential ::data-testing.schema/measure-test.create]
    opts :- :metabase.events.schema/write-opts]
   (data-testing.models/create-saved-tests! :model/MeasureTest rows opts)))

(mu/defn update-measure-tests! :- :nil
  "Apply the changes in each of `rows`, the id of a MeasureTest and the columns to change, which the column transforms of
  the model normalize and validate, publishing one update event for all."
  ([rows :- [:sequential ::data-testing.schema/measure-test.update]]
   (update-measure-tests! rows nil))
  ([rows :- [:sequential ::data-testing.schema/measure-test.update]
    opts :- :metabase.events.schema/write-opts]
   (data-testing.models/update-saved-tests! :model/MeasureTest rows opts)))

(mu/defn delete-measure-tests! :- :nil
  "Delete the MeasureTests with `ids`, removing them from their suites and clearing the test id of their runs,
  publishing one delete event for all."
  [ids :- [:sequential ms/PositiveInt]]
  (data-testing.models/delete-saved-tests! :measure :model/MeasureTest ids))

(defenterprise delete-measure-tests-for-measures!
  "Deletes the tests of the measures with `measure-ids` whatever the token says, since the rows outlive the feature."
  :feature :none
  [measure-ids]
  (delete-measure-tests! (data-testing.db/saved-test-ids-of-subjects :model/MeasureTest :measure_id (vec measure-ids))))

;;; -------------------------------------------------- Revisions ---------------------------------------------------

(def ^:private revision-columns
  [:measure_id :name :description :now :inputs :expectations])

(defn- revert-measure-test!
  [id _user-id snapshot]
  (update-measure-tests! [(assoc snapshot :id id)] {:writer :revert}))

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defn measure-database-id
  "The id of the Database of the query of `measure`."
  [measure]
  (data-testing.models/query-database-id (:definition measure)))

(methodical/defmethod t2/batched-hydrate [:model/MeasureTest :table]
  "Add the Table of each test's measure."
  [_model k measure-tests]
  (data-testing.models/with-subject-tables k measure-tests :measure_id :model/Measure))

(defmethod data-testing.models/saved-test-spec :model/MeasureTest [_model]
  {:test-type                :measure
   :subject-key              :measure_id
   :subject                  data-testing.db/measure
   :subjects                 data-testing.db/measures-by-ids
   :database-id              measure-database-id
   :database-columns         #{:definition}
   :subject-ids-of-databases measures/measure-ids-of-databases
   :validate-test            validate-test
   :check-testable           data-testing.subject.measure/check-testable
   :refuses-archived?        true})

(defmethod app-db-copy/spec :model/MeasureTest [_model]
  {:skip? false})

(defmethod serialization/spec :model/MeasureTest [_]
  {:schema              ::data-testing.schema/external-measure-test
   :insert!             #(create-measure-tests! % {:writer :import})
   :update!             #(do (update-measure-tests! % {:writer :import}) %)
   :delete!             delete-measure-tests!
   :copy                [:entity_id :name :description :inputs :expectations]
   :transform           {:measure_id (serialization/fk-transform :model/Measure)
                         :creator_id serialization/user-transform
                         :now        data-testing.models/now-transform}
   :storage-paths       data-testing.serialization/measure-test-storage-paths
   :import-dependencies data-testing.serialization/measure-test-import-dependencies
   :export-dependencies data-testing.serialization/saved-test-export-dependencies})

(defmethod remote-sync/spec :model/MeasureTest
  [_model]
  {:synced-items         data-testing.db/synced-measure-test-items
   :synced-filter-clause data-testing.db/synced-measure-tests-clause})

(defmethod eid-translation/spec :model/MeasureTest [_model]
  {:names [:measure-test]})

(defmethod revisions/spec :model/MeasureTest [_model]
  {:track         revision-columns
   :skip          [:creator_id :entity_id]
   :schema        ::data-testing.schema/measure-test.revision
   :authorize     :snapshot
   :before-revert #(data-testing.models/check-revert :model/MeasureTest %1 %2 %3)
   :revert!       revert-measure-test!})

(defmethod audit/spec :model/MeasureTest [_model]
  {:track          [:measure_id :name :description :now]
   :track-redacted [:creator_id :expectations :inputs]
   :skip           [:entity_id]})

(defmethod dependencies/spec :model/MeasureTest [model]
  (data-testing.dependencies/saved-test-spec model (data-testing.models/saved-test-spec model)))
