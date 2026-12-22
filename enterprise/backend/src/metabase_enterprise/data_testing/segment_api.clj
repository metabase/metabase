(ns metabase-enterprise.data-testing.segment-api
  "`/api/ee/segment-test`: saved tests of segments."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.models.segment-test :as data-testing.models.segment-test]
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
  "Call `thunk`, rethrowing a typed refusal as [[data-testing.errors/refusing]] does, under the `segment-test` prefix."
  [thunk :- ifn?]
  (data-testing.errors/refusing "segment-test" thunk))

(mu/defn- validate-test! :- :nil
  "Refuse a test of the Segment `segment-id` with the inputs, expectations and `now` of `definition` unless it could
  run."
  [segment-id :- ::lib.schema.id/segment
   definition :- ::data-testing.runner/definition]
  (refusing #(data-testing.models.segment-test/validate-test segment-id definition)))

(api.macros/defendpoint :get "/" :- [:sequential ::data-testing.schema/segment-test.response]
  "List the segment tests the caller can read, with their newest runs, optionally only those of one segment. The tests
  of archived segments are left out unless `include-archived` is true. Needs Data Studio access.

  A segment test, with its inputs and expectations, is readable by every user who can read its segment."
  [_route-params
   {:keys [segment-id include-archived]} :- [:map {:closed true}
                                             [:segment-id       {:optional true} [:maybe ms/PositiveInt]]
                                             [:include-archived {:default false} [:maybe ms/BooleanValue]]]]
  (api/check-data-studio-access)
  (-> (mi/readable (data-testing.db/segment-tests {:segment-id segment-id :include-archived? include-archived}))
      (t2/hydrate :table :last_run :database_refusal :can_run)))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/segment-test.response
  "Get a segment test with its newest run. Needs Data Studio access.

  A Data Studio user who can read the segment can read the test, with its inputs and expectations. `id` is a numeric
  id or an entity id."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/IdOrEntityId]]]
  (api/check-data-studio-access)
  (-> (api/read-check :model/SegmentTest (eid-translation/->id-or-404 :model/SegmentTest id))
      (t2/hydrate :table :last_run :database_refusal :can_run)))

(mr/def ::create-request
  "What a client sends to create a test."
  (data-testing.schema/test-create :segment_id :now))

(mr/def ::update-request
  "What a client sends to update a test. Omitted fields are left unchanged."
  (data-testing.schema/test-update :segment_id :now))

(api.macros/defendpoint :post "/" :- ::data-testing.schema/segment-test
  "Create a segment test. Its expectations read the output: the rows of the segment's table that match the segment's
  filter. Expectation SQL names the output `{{output}}`, spaces inside the braces allowed; any other `{{...}}` is
  refused. The test needs an input for the segment's table, and one for each table that the filter reads through a
  foreign key.

  The output has the columns of the segment's table that its input declares. When that input is SQL, the output has
  every column of the table.

  An input that gives rows must declare every column that the segment's query reads from the input's table: for the
  segment's table, the output's columns and the filter's; for a table read through a foreign key, every column. A test
  whose input lacks such a column is refused, naming the table and the columns. The check covers only the columns that
  the SQL parser places on one table. It skips the tables that Metabase hides, and the columns marked sensitive or
  retired. A test that it accepts can still fail when it runs. On a database that keeps the case of column names, a
  declared name that differs from the table's only in case does not match it.

  A test is refused when the SQL of an input or of an expectation is or holds a statement that the SQL parser keeps
  as text and lists no table for, such as `CALL`: the test cannot find the tables that such a statement names.

  A test of an archived segment is refused.

  A test of a segment whose definition is empty or cannot be read returns 403 for every user, admins included: such a
  definition names no database to check native query access on. A test of a segment on a table of the audit database
  returns 403 for every user, admins included: no one has native query access to the audit database. A test of a
  segment whose definition names no table, or a table that no longer exists, is refused as one whose query cannot be
  compiled.

  Refused with a 400 when another test of the segment has the same name as the new test."
  [_route-params
   _query-params
   {:keys [segment_id] :as body} :- ::create-request]
  (api/create-check :model/SegmentTest body)
  (validate-test! segment_id (data-testing.runner/test-definition body))
  (first (data-testing.models.segment-test/create-segment-tests! [(assoc body :creator_id api/*current-user-id*)])))

(api.macros/defendpoint :put "/:id" :- ::data-testing.schema/segment-test
  "Update a segment test. The update is refused when it leaves the test on an archived segment. `id` is a numeric id
  or an entity id.

  Refused with a 400 when the update changes the test's name or its segment, and another test of the
  resulting segment has the same name."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]
   _query-params
   body :- ::update-request]
  (let [id           (eid-translation/->id-or-404 :model/SegmentTest id-or-entity-id)
        segment-test (api/read-check :model/SegmentTest id)]
    (api/update-check segment-test body)
    (refusing #(data-testing.models/check-edit :model/SegmentTest (merge segment-test body)
                                               (data-testing.models/changed-keys segment-test body)))
    (when (seq body)
      (data-testing.models.segment-test/update-segment-tests! [(assoc body :id id)]))
    (data-testing.db/segment-test id)))

(api.macros/defendpoint :delete "/:id" :- :nil
  "Delete a segment test. `id` is a numeric id or an entity id."
  [{id-or-entity-id :id} :- [:map {:closed true}
                             [:id ms/IdOrEntityId]]]
  (let [id (eid-translation/->id-or-404 :model/SegmentTest id-or-entity-id)]
    (api/write-check :model/SegmentTest id)
    (data-testing.models.segment-test/delete-segment-tests! [id])
    nil))

(api.macros/defendpoint :post "/:id/run" :- ::data-testing.schema/run-result
  "Run a segment test. Needs read access to the test, permission to run its segment's definition, and native query
  access to the database of that definition, with no connection impersonation there. These are checked before any
  refusal of the test. A definition that is empty or cannot be read names no database, so a run of a test of it
  returns 403 for every user, admins included. A run of a test of a segment on a table of the audit database returns
  403 for every user, admins included: no one has native query access to the audit database.

  A 200 means the run happened: `:status` is then `passed` or `failed`, and every expectation reports what it found,
  including one that could not be evaluated, which comes back as that expectation's own `:error`.

  A 422 whose `:error-code` ends in `setup-failed`, `privilege-check-failed`, `query-failed` or
  `duplicate-output-columns` means the run started and failed: it is recorded in the run history with the status
  `error`. Any other 4xx status means the run was refused and nothing ran. A refusal of the test itself carries the
  `:error-code` naming which refusal it was, including the two 403s: the one for a user whose connection to the database
  is impersonated, and `segment-test.unreadable-fixture`, for an input that names a test fixture when the user may not
  read test fixtures. A missing test (404), missing read or run permission (403) or missing feature (402) carries none.

  A run of a test whose segment is archived is refused. A run of a test of a segment whose definition names no table,
  or names a table that no longer exists, is refused as one whose query cannot be compiled."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [segment-test (api/read-check :model/SegmentTest id)]
    (refusing #(data-testing.subject/check-not-impersonated
                (data-testing.models.segment-test/segment-database-id
                 (some-> (:segment_id segment-test) data-testing.db/segment))))
    (api/check-403 (mi/can-query? (t2/hydrate segment-test :can_query)))
    (refusing #(data-testing.runner/run-test! :segment
                                              (data-testing.models.segment-test/testable-segment
                                               (:segment_id segment-test))
                                              segment-test))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/segment-test` routes."
  (api.macros/ns-handler *ns* +auth))
