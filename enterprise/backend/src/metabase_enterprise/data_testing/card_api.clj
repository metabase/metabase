(ns metabase-enterprise.data-testing.card-api
  "`/api/ee/card-test`: saved tests of cards."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.card-test :as data-testing.models.card-test]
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

(set! *warn-on-reflection* true)

(mu/defn- refusing :- [:maybe ::data-testing.schema/run-result]
  "Call `thunk`, rethrowing a typed refusal as [[data-testing.errors/refusing]] does, under the `card-test` prefix."
  [thunk :- ifn?]
  (data-testing.errors/refusing "card-test" thunk))

(mu/defn- validate-test! :- :nil
  "Refuse a test of the Card `card-id` with the inputs, expectations and `now` of `definition` unless it could run."
  [card-id    :- ::lib.schema.id/card
   definition :- ::data-testing.runner/definition]
  (refusing #(data-testing.models.card-test/validate-test card-id definition)))

(api.macros/defendpoint :get "/" :- [:sequential ::data-testing.schema/card-test.response]
  "List the card tests the caller can read, with their newest runs, optionally only those of one card. The tests of
  archived cards are left out unless `include-archived` is true. Needs Data Studio access.

  A card test, with its inputs and expectations, is readable by every user who can read its card."
  [_route-params
   {:keys [card-id include-archived]} :- [:map {:closed true}
                                          [:card-id          {:optional true} [:maybe ms/PositiveInt]]
                                          [:include-archived {:default false} [:maybe ms/BooleanValue]]]]
  (api/check-data-studio-access)
  (-> (mi/readable (data-testing.db/card-tests {:card-id card-id :include-archived? include-archived}))
      (t2/hydrate :last_run :database_refusal :can_run)))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/card-test.response
  "Get a card test with its newest run.

  A card test, with its inputs and expectations, is readable by every user who can read its card. `id` is a numeric id
  or an entity id."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/IdOrEntityId]]]
  (-> (api/read-check :model/CardTest (eid-translation/->id-or-404 :model/CardTest id))
      (t2/hydrate :last_run :database_refusal :can_run)))

(mr/def ::create-request
  "What a client sends to create a test."
  (data-testing.schema/test-create :card_id ::lib.schema.id/card))

(mr/def ::update-request
  "What a client sends to update a test. Omitted fields are left unchanged."
  (data-testing.schema/test-update :card_id ::lib.schema.id/card))

(api.macros/defendpoint :post "/" :- ::data-testing.schema/card-test
  "Create a card test. Its expectations read the result of the card's query without remapped columns and without the
  default row limit. Expectation SQL names that result `{{output}}`, spaces inside the braces allowed; any other
  `{{...}}` is refused.

  A card with a parameter that needs a value and has no default cannot be tested: a test cannot set parameter values.
  A run is refused when the card's result has two columns of one name, since the run stores the result in a table.
  On a database that ignores case in column names, two names that differ only in case are one name.

  An input that gives rows must declare every column that the card's query reads from the input's table. A test
  whose input lacks such a column is refused, naming the table and the columns. The check covers only the columns that
  the SQL parser places on one table. It skips the tables that Metabase hides, and the columns marked sensitive or
  retired. A test that it accepts can still fail when it runs. On a database that keeps the case of column names, a
  declared name that differs from the table's only in case does not match it.

  A test is refused when the card's SQL, or the SQL of an input or of an expectation, is or holds a statement that
  the SQL parser keeps as text and lists no table for, such as `CALL`: the test cannot find the tables that such a
  statement names.

  A test of an archived card is refused.

  A test of a card with no query returns 403 for every user, admins included: native query access is checked on the
  database of the card's query, and there is none. A test of a card whose query is on the audit database returns 403 for
  every user, admins included: no one has native query access to the audit database.

  Refused with a 400 when another test of the card has the same name as the new test."
  [_route-params
   _query-params
   {:keys [card_id] :as body} :- ::create-request]
  (api/create-check :model/CardTest body)
  (validate-test! card_id (data-testing.runner/test-definition body))
  (first (data-testing.models.card-test/create-card-tests! [(assoc body :creator_id api/*current-user-id*)])))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/card-test
  "Update a card test. The update is refused when it leaves the test on an archived card.

  A card with a parameter that needs a value and has no default cannot be tested: a test cannot set parameter values.
  A run is refused when the card's result has two columns of one name, since the run stores the result in a table.
  On a database that ignores case in column names, two names that differ only in case are one name.

  `id` is a numeric id or an entity id.

  Refused with a 400 when the update changes the test's name or its card, and another test of the
  resulting card has the same name."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]
   _query-params
   body :- ::update-request]
  (let [id        (eid-translation/->id-or-404 :model/CardTest id-or-entity-id)
        card-test (api/read-check :model/CardTest id)]
    (api/update-check card-test body)
    (refusing #(data-testing.models/check-edit :model/CardTest (merge card-test body)
                                               (data-testing.models/changed-keys card-test body)))
    (when (seq body)
      (data-testing.models.card-test/update-card-tests! [(assoc body :id id)]))
    (data-testing.db/card-test id)))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a card test. `id` is a numeric id or an entity id."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]]
  (let [id (eid-translation/->id-or-404 :model/CardTest id-or-entity-id)]
    (api/write-check :model/CardTest id)
    (data-testing.models.card-test/delete-card-tests! [id])
    nil))

(api.macros/defendpoint :post "/:id/run" :- ::data-testing.schema/run-result
  "Run a card test. Needs read access to the test, permission to run its card's query, and native query access to the
  database of that query, with no connection impersonation there.

  A card with a parameter that needs a value and has no default cannot be tested: a test cannot set parameter values.
  A run is refused when the card's result has two columns of one name, since the run stores the result in a table.
  On a database that ignores case in column names, two names that differ only in case are one name.

  A 200 means the run happened: `:status` is then `passed` or `failed`, and every expectation reports what it found,
  including one that could not be evaluated, which comes back as that expectation's own `:error`.

  A 422 whose `:error-code` ends in `setup-failed`, `privilege-check-failed`, `query-failed` or
  `duplicate-output-columns` means the run started and failed: it is recorded in the run history with the status
  `error`. Any other 4xx status means the run was refused and nothing ran. A refusal of the test itself carries the
  `:error-code` naming which refusal it was, including the two 403s: the one for a user whose connection to the database
  is impersonated, and `card-test.unreadable-fixture`, for an input that names a test fixture when the user may not read
  test fixtures. A missing test (404), missing read or run permission (403) or missing feature (402) carries none.

  A run of a test whose card is archived is refused. A run of a test of a card with no query returns 403 for every
  user, admins included: native query access is checked on the database of the card's query, and there is none. A run of
  a test of a card whose query is on the audit database returns 403 for every user, admins included: no one has native
  query access to the audit database."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [card-test (api/read-check :model/CardTest id)]
    (refusing #(data-testing.subject/check-not-impersonated
                (data-testing.models.card-test/card-database-id (some-> (:card_id card-test) data-testing.db/card))))
    (api/check-403 (mi/can-query? (t2/hydrate card-test :can_query)))
    (refusing #(data-testing.runner/run-test! :card
                                              (data-testing.models.card-test/testable-card (:card_id card-test))
                                              card-test))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/card-test` routes."
  (api.macros/ns-handler *ns* +auth))
