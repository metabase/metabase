(ns metabase-enterprise.data-testing.action-api
  "`/api/ee/action-test`: saved tests of actions."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.action-test :as data-testing.models.action-test]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.models.interface :as mi]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mu/defn- refusing :- [:maybe ::data-testing.schema/run-result]
  "Call `thunk`, rethrowing a typed refusal as [[data-testing.errors/refusing]] does, under the `action-test` prefix."
  [thunk :- ifn?]
  (data-testing.errors/refusing "action-test" thunk))

(mu/defn- validate-test! :- :nil
  "Refuse a test of the Action `action-id` with the inputs, expectations and parameter values of `definition` unless it
  could run."
  [action-id  :- ms/PositiveInt
   definition :- ::data-testing.runner/definition]
  (refusing #(data-testing.models.action-test/validate-test action-id definition)))

(api.macros/defendpoint :get "/" :- [:sequential ::data-testing.schema/action-test.response]
  "List the action tests the caller can read, with their newest runs, optionally only those of one action. The tests
  of archived actions are left out unless `include-archived` is true. Needs Data Studio access.

  An action test, with its parameter values, inputs and expectations, is readable by every user who can read its
  action."
  [_route-params
   {:keys [action-id include-archived]} :- [:map {:closed true}
                                            [:action-id        {:optional true} [:maybe ms/PositiveInt]]
                                            [:include-archived {:default false} [:maybe ms/BooleanValue]]]]
  (api/check-data-studio-access)
  (-> (mi/readable (data-testing.db/action-tests {:action-id action-id :include-archived? include-archived}))
      (t2/hydrate :last_run :database_refusal :can_run)))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/action-test.response
  "Get an action test with its newest run.

  An action test, with its parameter values, inputs and expectations, is readable by every user who can read its
  action."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (-> (api/read-check :model/ActionTest id)
      (t2/hydrate :last_run :database_refusal :can_run)))

(mr/def ::create-request
  "What a client sends to create a test."
  [:merge
   (data-testing.schema/test-create :action_id ::lib.schema.id/action)
   ::data-testing.schema/action-test.parameters])

(mr/def ::update-request
  "What a client sends to update a test. Omitted fields are left unchanged."
  [:merge
   (data-testing.schema/test-update :action_id ::lib.schema.id/action)
   ::data-testing.schema/action-test.parameters])

(api.macros/defendpoint :post "/" :- ::data-testing.schema/action-test
  "Create an action test. A run gives the action's parameters the test's `parameters`, by parameter id or slug, as
  `POST /api/action/:id/execute` does: a parameter left out takes its default, and a value for a hidden parameter or
  for no parameter of the action is refused. A test that leaves a required parameter with no value and no default is
  refused. The action's SQL then runs against the test's inputs, and the expectations read the tables after it, by
  their real names.

  Only query actions can be tested, on a database with actions enabled, a writable connection of its own, a default
  login that may not change tables where the driver lists table privileges, and no database routing. A database with a
  workspace schema is exempt from the writable-connection and default-login requirements. A run sends the action's SQL
  to the database as written, with the test's tables in place of the tables it names. An `equals` expectation is
  refused: an action has no output to compare. A test is refused when the action's SQL, or the SQL of an input or of an
  expectation, is or holds a statement that the SQL parser keeps as text and lists no table for, such as `CALL` or
  MySQL's `REPLACE INTO`: the test cannot find the tables that such a statement names.

  The test's tables have the columns that the test's inputs give, and none of the keys, constraints, defaults or
  triggers of the tables they stand for. A run can therefore differ from the action: an upsert finds no key to
  conflict on, an id that the database generates is not filled in, and a write that breaks a constraint is not
  refused.

  Refused with a 400 when another test of the action has the same name as the new test."
  [_route-params
   _query-params
   {:keys [action_id] :as body} :- ::create-request]
  (api/create-check :model/ActionTest body)
  (validate-test! action_id (data-testing.runner/test-definition body))
  (first (data-testing.models.action-test/create-action-tests! [(assoc body :creator_id api/*current-user-id*)])))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/action-test
  "Update an action test. When the request body changes the action, the parameter values, the inputs or the
  expectations, the updated test is checked as a new test is checked. The update is refused when it leaves the test on
  an archived action.

  Refused with a 400 when the update changes the test's name or its action, and another test of the
  resulting action has the same name."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]
   _query-params
   body :- ::update-request]
  (let [action-test (api/read-check :model/ActionTest id)]
    (api/update-check action-test body)
    (refusing #(data-testing.models/check-edit :model/ActionTest (merge action-test body)
                                               (data-testing.models/changed-keys action-test body)))
    (when (seq body)
      (data-testing.models.action-test/update-action-tests! [(assoc body :id id)])))
  (data-testing.db/action-test id))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete an action test."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (api/write-check :model/ActionTest id)
  (data-testing.models.action-test/delete-action-tests! [id])
  nil)

(api.macros/defendpoint :post "/:id/run" :- ::data-testing.schema/run-result
  "Run an action test. Needs read access to the test, to its action and to every card that the action's SQL includes,
  and native query access to the action's database, with no connection impersonation there. A run is refused on a
  database with actions turned off, with no writable connection of its own, with a default login that may change tables
  where the driver lists table privileges, or with database routing. A database with a workspace schema is exempt from
  the writable-connection and default-login requirements. The action's SQL runs as written on the database's default
  connection, with temp tables in place of the tables it names, in a transaction that rolls back. A rollback does not
  undo every change that SQL can make: where the default connection's login can write to the database's own tables, a
  run can change real data. A persisted model that the action's SQL includes runs as its query, not from its cache
  table. The temp tables have none of the keys, constraints, defaults or triggers of the tables they stand for, so a run
  can differ from the action where its SQL depends on them. The run is recorded in the test's run history and in the
  audit log as an action-test run, not as an execution of the action.

  A 200 means the run happened: `:status` is then `passed` or `failed`, and every expectation reports what it found,
  including one that could not be evaluated, which comes back as that expectation's own `:error`.

  A 422 whose `:error-code` ends in `setup-failed`, `privilege-check-failed` or `query-failed` means the run started and
  failed: it is recorded in the run history with the status `error`. Any other 4xx status means the run was refused and
  nothing ran. A refusal of the test itself carries the `:error-code` naming which refusal it was, including the 403
  for a user whose connection to the database is impersonated; a missing test (404), missing read or run permission
  (403) or missing feature (402) carries none."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [action-test (api/read-check :model/ActionTest id)
        action      (data-testing.db/action (:action_id action-test))]
    (refusing #(data-testing.subject/check-not-impersonated (:database_id action)))
    (api/check-403 (mi/can-query? (t2/hydrate action-test :can_query)))
    (refusing #(data-testing.runner/run-test! :action action action-test))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/action-test` routes."
  (api.macros/ns-handler *ns* +auth))
