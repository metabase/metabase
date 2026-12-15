(ns metabase-enterprise.data-testing.api
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.eid-translation.core :as eid-translation]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mu/defn- refusing :- [:maybe ::data-testing.schema/run-result]
  "Call `thunk`, rethrowing a typed refusal as [[data-testing.errors/refusing]] does, under the `transform-test` prefix."
  [thunk :- ifn?]
  (data-testing.errors/refusing "transform-test" thunk))

(api.macros/defendpoint :get "/" :- [:sequential ::data-testing.schema/transform-test.response]
  "List the transform tests with their newest runs, optionally only those of one transform."
  [_route-params
   {:keys [transform-id]} :- [:map {:closed true}
                              [:transform-id {:optional true} [:maybe ms/PositiveInt]]]]
  (api/check-data-studio-access)
  (-> (mi/readable (data-testing.db/transform-tests {:transform-id transform-id}))
      (t2/hydrate :last_run :database_refusal :can_run)))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/transform-test.response
  "Get a transform test with its newest run. `id` is a numeric id or an entity id."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/IdOrEntityId]]]
  (-> (api/read-check :model/TransformTest (eid-translation/->id-or-404 :model/TransformTest id))
      (t2/hydrate :last_run :database_refusal :can_run)))

(mr/def ::create-request
  "What a client sends to create a test."
  (data-testing.schema/test-create :transform_id ::lib.schema.id/transform))

(mr/def ::update-request
  "What a client sends to update a test. Omitted fields are left unchanged."
  (data-testing.schema/test-update :transform_id ::lib.schema.id/transform))

(api.macros/defendpoint :post "/" :- ::data-testing.schema/transform-test
  "Create a transform test.

  An input that gives rows must declare every column that the transform's query reads from the input's table. A test
  whose input lacks such a column is refused, naming the table and the columns. The check covers only the columns that
  the SQL parser places on one table. It skips the tables that Metabase hides, and the columns marked sensitive or
  retired. A test that it accepts can still fail when it runs. On a database that keeps the case of column names, a
  declared name that differs from the table's only in case does not match it.

  A test is refused when the transform's SQL, or the SQL of an input or of an expectation, is or holds a statement
  that the SQL parser keeps as text and lists no table for, such as `CALL`: the test cannot find the tables that such
  a statement names.

  Refused with a 400 when another test of the transform has the same name as the new test."
  [_route-params
   _query-params
   {:keys [transform_id] :as body} :- ::create-request]
  (api/create-check :model/TransformTest body)
  (refusing #(data-testing.runner/validate-test :transform
                                                (data-testing.db/transform transform_id)
                                                (data-testing.runner/test-definition body)))
  (first (data-testing.models/create-transform-tests! [(assoc body :creator_id api/*current-user-id*)])))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/transform-test
  "Update a transform test. `id` is a numeric id or an entity id.

  Refused with a 400 when the update changes the test's name or its transform, and another test of the
  resulting transform has the same name."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]
   _query-params
   body :- ::update-request]
  (let [id             (eid-translation/->id-or-404 :model/TransformTest id-or-entity-id)
        transform-test (api/read-check :model/TransformTest id)]
    (api/update-check transform-test body)
    (refusing #(data-testing.models/check-edit :model/TransformTest (merge transform-test body)
                                               (data-testing.models/changed-keys transform-test body)))
    (when (seq body)
      (data-testing.models/update-transform-tests! [(assoc body :id id)]))
    (data-testing.db/transform-test id)))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a transform test. `id` is a numeric id or an entity id."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]]
  (let [id (eid-translation/->id-or-404 :model/TransformTest id-or-entity-id)]
    (api/write-check :model/TransformTest id)
    (data-testing.models/delete-transform-tests! [id])
    nil))

(api.macros/defendpoint :post "/:id/run" :- ::data-testing.schema/run-result
  "Run a transform test. Needs read access to the test and its transform, and native query access to the transform's
  source database, with no connection impersonation there: a test's inputs and expectations are SQL run on that
  database.

  A 200 means the run happened: `:status` is then `passed` or `failed`, and every expectation
  reports what it found — including one that could not be evaluated, which comes back as that
  expectation's own `:error` rather than discarding the answers of the others.

  A 422 whose `:error-code` ends in `setup-failed`, `privilege-check-failed`, `query-failed` or
  `duplicate-output-columns` means the run started and failed: it is recorded in the run history with the status
  `error`. Any other 4xx status means the run was refused and nothing ran. A refusal of the test itself carries the
  `:error-code` naming which refusal it was, as [[refusing]] describes, including the 403 for a user whose connection
  to the database is impersonated; a missing test (404), missing read or run permission (403) or missing feature
  (402) carries none."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [transform-test (api/read-check :model/TransformTest id)
        transform      (api/read-check :model/Transform (:transform_id transform-test))]
    (refusing #(data-testing.subject/check-not-impersonated (transforms-base.i/source-db-id transform)))
    (api/check-403 (mi/can-query? (t2/hydrate transform-test :can_query)))
    (refusing #(data-testing.runner/run-test! :transform transform transform-test))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/transform-test` routes."
  (api.macros/ns-handler *ns* +auth))
