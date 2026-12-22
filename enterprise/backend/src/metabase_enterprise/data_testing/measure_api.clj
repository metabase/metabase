(ns metabase-enterprise.data-testing.measure-api
  "`/api/ee/measure-test`: saved tests of measures."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.measure-test :as data-testing.models.measure-test]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(mu/defn- refusing :- [:maybe ::data-testing.schema/run-result]
  "Call `thunk`, rethrowing a typed refusal as [[data-testing.errors/refusing]] does, under the `measure-test` prefix."
  [thunk :- ifn?]
  (data-testing.errors/refusing "measure-test" thunk))

(mu/defn- validate-test! :- :nil
  "Refuse a test of the Measure `measure-id` with the inputs, expectations and `now` of `definition` unless it could
  run."
  [measure-id :- ::lib.schema.id/measure
   definition :- ::data-testing.runner/definition]
  (refusing #(data-testing.models.measure-test/validate-test measure-id definition)))

(api.macros/defendpoint :get "/" :- [:sequential ::data-testing.schema/measure-test.response]
  "List the measure tests the caller can read, with their newest runs, optionally only those of one measure. The tests
  of archived measures are left out unless `include-archived` is true. Needs Data Studio access.

  A measure test, with its inputs and expectations, is readable by every user who can read its measure."
  [_route-params
   {:keys [measure-id include-archived]} :- [:map {:closed true}
                                             [:measure-id       {:optional true} [:maybe ms/PositiveInt]]
                                             [:include-archived {:default false} [:maybe ms/BooleanValue]]]]
  (api/check-data-studio-access)
  (-> (mi/readable (data-testing.db/measure-tests {:measure-id measure-id :include-archived? include-archived}))
      (t2/hydrate :table :last_run :database_refusal :can_run)))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/measure-test.response
  "Get a measure test with its newest run. Needs Data Studio access.

  A Data Studio user who can read the measure can read the test, with its inputs and expectations. `id` is a numeric
  id or an entity id."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/IdOrEntityId]]]
  (api/check-data-studio-access)
  (-> (api/read-check :model/MeasureTest (eid-translation/->id-or-404 :model/MeasureTest id))
      (t2/hydrate :table :last_run :database_refusal :can_run)))

(mr/def ::create-request
  "What a client sends to create a test."
  (data-testing.schema/test-create :measure_id :now))

(mr/def ::update-request
  "What a client sends to update a test. Omitted fields are left unchanged."
  (data-testing.schema/test-update :measure_id :now))

(api.macros/defendpoint :post "/" :- ::data-testing.schema/measure-test
  "Create a measure test. Its expectations read the output: one row with one column, `result`, holding the measure's
  aggregated value over the inputs, whatever the measure computes. Expectation SQL names the output `{{output}}`, spaces
  inside the braces allowed; any other `{{...}}` is refused. The test needs an input for each table that the measure's
  query reads.

  An input that gives rows must declare every column that the measure's query reads from the input's table. A test
  whose input lacks such a column is refused, naming the table and the columns. The check covers only the columns
  that the SQL parser can assign to a single table, and skips the tables that Metabase hides and the columns marked
  sensitive or retired. A test that passes the check can still fail when it runs. On a database that keeps the case
  of column names, a declared name that differs from the table's name for the column only in case does not match it.

  A test is refused when the SQL of an input or of an expectation is or holds a statement that the SQL parser keeps
  as text and lists no table for, such as `CALL`: the test cannot find the tables that such a statement names.

  A test of an archived measure is refused. A test is refused with 403 when the current user's connection to the
  measure's database is impersonated.

  A test of a measure whose definition is empty or cannot be read returns 403 for every user, admins included: such a
  definition names no database to check native query access on. A test of a measure on a table of the audit database
  returns 403 for every user, admins included: no one has native query access to the audit database. A test of a
  measure whose definition names no table, names a table that no longer exists, or has other than one aggregation is
  refused as one whose query cannot be compiled.

  Refused with a 400 when another test of the measure has the same name as the new test."
  [_route-params
   _query-params
   {measure-id :measure_id :as body} :- ::create-request]
  (api/create-check :model/MeasureTest body)
  (validate-test! measure-id (data-testing.runner/test-definition body))
  (first (data-testing.models.measure-test/create-measure-tests! [(assoc body :creator_id api/*current-user-id*)])))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/measure-test
  "Update a measure test. Needs edit access to the measure. An update that changes the inputs, the expectations or
  `now` also needs native query access to the measure's database, and one that changes the measure needs what creating
  a test of the new measure needs.

  An update that changes the measure, the inputs, the expectations or `now` is refused when the definition of a new test
  with the resulting values would be: for example, when the current user's connection to the measure's database is
  impersonated. Any other update is refused when it leaves the test on an archived measure. `id` is a numeric id or an
  entity id.

  Refused with a 400 when the update changes the test's name or its measure, and another test of the
  resulting measure has the same name."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]
   _query-params
   body :- ::update-request]
  (let [id           (eid-translation/->id-or-404 :model/MeasureTest id-or-entity-id)
        measure-test (api/read-check :model/MeasureTest id)]
    (api/update-check measure-test body)
    (refusing #(data-testing.models/check-edit :model/MeasureTest (merge measure-test body)
                                               (data-testing.models/changed-keys measure-test body)))
    (when (seq body)
      (data-testing.models.measure-test/update-measure-tests! [(assoc body :id id)]))
    (data-testing.db/measure-test id)))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a measure test. `id` is a numeric id or an entity id."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]]
  (let [id (eid-translation/->id-or-404 :model/MeasureTest id-or-entity-id)]
    (api/write-check :model/MeasureTest id)
    (data-testing.models.measure-test/delete-measure-tests! [id])
    nil))

(api.macros/defendpoint :post "/:id/run" :- ::data-testing.schema/run-result
  "Run a measure test. Needs read access to the test, permission to run its measure's definition, and native query
  access to the database of that definition. The checks come in this order: read access; a typed 403 for a user whose
  connection to that database is impersonated; run permission and native query access; then the test's other
  refusals. A definition that is empty or cannot be read names no database, so a run of a test of it returns 403 for
  every user, admins included. A run of a test of a measure on a table of the audit database returns
  403 for every user, admins included: no one has native query access to the audit database.

  A 200 means the run happened: `:status` is then `passed` or `failed`, and every expectation reports what it found,
  including one that could not be evaluated, which comes back as that expectation's own `:error`.

  A 422 whose `:error-code` ends in `setup-failed`, `privilege-check-failed`, `query-failed` or
  `duplicate-output-columns` means the run started and failed: it is recorded in the run history with the status
  `error`. Any other 4xx status means the run was refused and nothing ran. A refusal carries the `:error-code` naming
  which refusal it was, including the two 403s: the one for a user whose connection to the database is
  impersonated, and `measure-test.unreadable-fixture`, for an input that names a test fixture when the user may not
  read test fixtures. A missing test (404), missing read, run or native query permission (403), or missing
  feature (402) carries none.

  A run of a test whose measure is archived is refused. A run of a test of a measure whose definition names no table,
  names a table that no longer exists, or has other than one aggregation is refused as one whose query cannot be
  compiled."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [measure-test (api/read-check :model/MeasureTest id)]
    (refusing #(data-testing.subject/check-not-impersonated
                (data-testing.models.measure-test/measure-database-id
                 (some-> (:measure_id measure-test) data-testing.db/measure))))
    (api/check-403 (mi/can-query? (t2/hydrate measure-test :can_query)))
    (refusing #(data-testing.runner/run-test! :measure
                                              (data-testing.models.measure-test/testable-measure
                                               (:measure_id measure-test))
                                              measure-test))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/measure-test` routes."
  (api.macros/ns-handler *ns* +auth))
