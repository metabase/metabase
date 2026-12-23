(ns metabase-enterprise.data-testing.run-api
  (:require
   [java-time.api :as t]
   [metabase-enterprise.data-testing.adhoc :as data-testing.adhoc]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.health :as data-testing.health]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.serialization.core :as ee.serialization]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-processor.parameters.dates :as params.dates]
   [metabase.request.core :as request]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(set! *warn-on-reflection* true)

(mu/defn- readable-test-ids :- [:set ms/PositiveInt]
  "The ids of the `test-type` tests the current user can read."
  [test-type :- ::data-testing.schema/test-type]
  (into #{}
        (map :id)
        (mi/readable (data-testing.db/saved-tests (:model (data-testing.test-type/spec test-type))))))

(mu/defn- timestamp-range :- [:maybe [:tuple [:maybe ms/TemporalInstant] [:maybe ms/TemporalInstant]]]
  "The `[start end]` instants of the date filter `date-string`, or nil when it is nil."
  [date-string :- [:maybe :string]]
  (when date-string
    (let [{:keys [start end]} (try
                                (params.dates/date-string->range date-string {:inclusive-end? false})
                                (catch Exception e
                                  (throw (ex-info (tru "Failed to parse datetime value: {0}" date-string)
                                                  {:status-code 400}
                                                  e))))]
      [(some-> start u.date/parse) (some-> end u.date/parse)])))

(api.macros/defendpoint :get "/" :- ::data-testing.schema/data-test-runs.response
  "List the runs of the tests of `test-type` that the caller can read, newest first. With `test-id`, only the runs of
  that test. Without it, the caller needs Data Studio access. The runs of a test that was deleted are not listed."
  {:paging [:limit :offset]}
  [_route-params
   {:keys [test-type test-id statuses start-time end-time]}
   :- [:map {:closed true}
       [:test-type  ::data-testing.schema/test-type]
       [:test-id    {:optional true} [:maybe ms/PositiveInt]]
       [:statuses   {:optional true} [:maybe (ms/QueryVectorOf ::data-testing.schema/run-status)]]
       [:start-time {:optional true} [:maybe ms/NonBlankString]]
       [:end-time   {:optional true} [:maybe ms/NonBlankString]]]]
  (let [test-ids                          (if test-id
                                            (do (api/read-check (:model (data-testing.test-type/spec test-type)) test-id)
                                                #{test-id})
                                            (do (api/check-data-studio-access)
                                                (readable-test-ids test-type)))
        [started-at-start started-at-end] (timestamp-range start-time)
        [ended-at-start ended-at-end]     (timestamp-range end-time)
        filters                           {:test-type        test-type
                                           :test-ids         test-ids
                                           :statuses         statuses
                                           :started-at-start started-at-start
                                           :started-at-end   started-at-end
                                           :ended-at-start   ended-at-start
                                           :ended-at-end     ended-at-end}
        limit                             (or (request/limit) 20)
        offset                            (or (request/offset) 0)]
    {:data   (t2/hydrate (data-testing.db/test-runs filters limit offset) :initiated_by_user)
     :limit  limit
     :offset offset
     :total  (data-testing.db/test-run-count filters)}))

(defn- can-read-rows-of-database?
  "Whether the current user sees every row of the Database `database-id`: unrestricted view-data, no sandbox, no
  connection impersonation."
  [database-id]
  (and (perms/at-least-as-permissive? :perms/view-data
                                      (get (perms/every-table-in-database-permissions-for-user
                                            (perms/user-info api/*current-user-id*) :perms/view-data [database-id])
                                           database-id)
                                      :unrestricted)
       (not (perms/sandboxed-user-for-db? database-id))
       (not (perms/impersonation-enforced-for-db? database-id))))

(mu/defn- has-run-permissions? :- :boolean
  "Whether the current user has the permissions that a run of `saved-test` needs: its `:can_query` holds, and they may
  read test fixtures when an input of it names one. It does not depend on whether the subject is archived.

  It reads the inputs that the test has now. When it stands for the permissions of a past run, as in
  [[can-read-result?]], it is an approximation in both directions, since a run does not record whether it read a
  fixture: a fixture added to the inputs later counts against a run made from rows, and a fixture replaced with rows
  later no longer counts against a run made from the fixture."
  [saved-test :- ::data-testing.schema/saved-test]
  (boolean (and (mi/can-query? (t2/hydrate saved-test :can_query))
                (data-testing.fixture/readable-inputs? (:inputs saved-test)))))

(mu/defn- can-read-result? :- :boolean
  "Whether the current user may read the stored result of `run`, a run of `saved-test`.

  The result can hold rows that no data permission limited. So it goes to an admin, and to the user who started the
  run while they still have the permissions that a run of the test needs and see every row of the Database the run
  recorded, its `:database_id`. Archiving the subject does not take the result away. A run with no `:database_id` is
  admin-only.

  The permissions are checked against the test's current inputs, not those of the run. So for a user who may not read
  test fixtures, a fixture added to the inputs hides the results of older runs made from rows, and fixture inputs
  replaced with rows show again the results of older runs made from the fixture."
  [run        :- ::data-testing.schema/stored-data-test-run
   saved-test :- ::data-testing.schema/saved-test]
  (boolean
   (or (mi/superuser?)
       (and (some? (:initiated_by run))
            (= (:initiated_by run) api/*current-user-id*)
            (has-run-permissions? saved-test)
            (some-> (:database_id run) can-read-rows-of-database?)))))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/data-test-run.detail
  "Get a run with the user who started it and its stored result. The caller needs read access to the run's test. The
  run of a deleted test is not found.

  `:result` is nil and `:can_read_result` false unless the caller may see the result."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [{test-type :test_type, test-id :test_id, :as run} (api/check-404 (data-testing.db/test-run id))
        model                                             (:model (data-testing.test-type/spec test-type))]
    (api/check-404 (and model test-id))
    (let [readable? (can-read-result? run (api/read-check model test-id))]
      (-> (api/check-404 (data-testing.db/test-run-detail test-type test-id id readable?))
          (t2/hydrate :initiated_by_user)
          (cond-> (not readable?) (assoc :result nil))
          (assoc :can_read_result readable?)))))

(defn- json-array-or-value
  "`x` as the vector it holds when it is a string holding a JSON array, else `x`, which the schema then refuses."
  [x]
  (or (when (string? x)
        (let [decoded (try (json/decode x) (catch Exception _ nil))]
          (when (sequential? decoded)
            (vec decoded))))
      x))

(api.macros/defendpoint :post "/adhoc" :- ::data-testing.schema/adhoc-run
  "Run the transform, card, segment and measure tests of a serialization archive, all of them or those that `tests`
  names, and save nothing: no test, no run, no event. Superusers only. An action test is refused.

  A test runs against the transform, card (question, model or metric), segment or measure it names: the archive's, or
  else this instance's with that entity id; it is refused as a saved test of it would be, for example when it is
  archived. A fixture that an input names is found the same way, and so are the cards, segments, measures and snippets
  that a subject uses, by entity id and at any depth: when the archive holds one, every query reads the archive's
  version, also a query saved on this instance, and also when that version is archived, as a saved run reads archived
  content. A table that an archive transform writes is read from the archive when this instance has no table, active or
  not, with that schema and name; its columns are those the tests declare for it in `rows` and `fixture` inputs, of the
  types their `cast_type` maps to. Databases, and the other Tables and Fields, resolve on this instance only, by name,
  and are never created. A test whose subject names a reference that neither the archive nor this instance has is
  `error`.

  Limits:
  - A table that the archive serves gets no columns from an `sql` input, nor from an input whose `table` leaves out
    the `schema` that the transform writing it sets. It gets the columns that all the tests of the request declare
    for it, except the tests of a transform that an import skips, so declare the same columns in every test that
    reads it.
  - An archive transform that an import skips, because an older export left it without its source database, supplies
    nothing: its tests are `error`, the table it writes is not served, and the columns its tests declare do not count.
  - A table that the archive serves has no column statistics, so a test whose subject bins a numeric column of it is
    `refused`, unless filters in the same stage of the query give that column both a minimum and a maximum.
  - When this instance has a table that an archive transform writes, a subject reads that table with the columns it
    has here. A test of an MBQL subject whose own query reads a column that only the archive's transform adds is an
    `error`.
  - Archive content of a Database other than the subject's makes the test an `error` when a subject from the archive
    names it, and `refused` when another query reads it.
  - A card whose query is the MBQL 4 of an older export over another card, with the database `database/__virtual`,
    does not import, since its Database is not resolved. The test is an `error` when the card is its subject or a
    subject from the archive names it, and `refused` when another query reads it.
  - SQL can read a column of this instance that is sensitive, retired or inactive, except through a field filter in SQL
    from the archive that itself names archive content. An MBQL query from the archive that itself names archive
    content, or a table that the archive serves, cannot name one either. In both cases the test is an `error` when the
    query is its subject's, and `refused` when it is that of a card, segment or measure that the subject uses. An MBQL
    query that names neither can name a sensitive or a retired column of its own source table. With one of a joined
    table, or an inactive one, the test can be `refused`, or the output can lack the column. A card that the subject
    uses makes the test `refused` too when its result metadata names such a column and also a table that an archive
    transform writes.
  - Archive content that a subject uses but that does not import makes its test `refused`, with the import's message.
    An import can also refuse a card for its dashboard or collection, such as a card that is not archived in one that
    is. The run does not check that, so such a test can pass. Archive content that no subject uses does not affect the
    results.
  - A segment or measure on a table that neither this instance nor an archive transform has makes the test of a
    subject whose own query names it an `error`, as a table that the query names would. A test whose subject uses it
    through a card is `refused`.
  - A test of a segment or measure on a table that only an archive transform writes can pass here. Right after the
    import it is `refused` as a saved test, since the table is inactive until this instance has it.

  The response has one result per test file, sorted by `file`, then one per entity id of `tests` that no test file
  has. A result's `status` is `passed` or `failed` when the test ran. It is `refused` when the run was refused for a
  reason that has an `error_code` or for a missing permission, or when ad hoc runs do not run tests of that type. It is
  `missing` when neither the archive nor this instance has the test's subject, or when the archive has no test with an
  entity id of `tests`. It is `error` when the archive's subject does not import, or when the run failed for any other
  reason; but a segment or measure whose definition an import refuses, or a model in SQL with a variable, makes its test
  `refused`. A result that is not `passed` or `failed` has `error`, with a `message`, and for most refusals an
  `error_code`. The response's top-level `status` is `passed` iff every result is `passed`, so an archive with no tests
  gives `passed`.

  Takes an archive for which `POST /api/ee/serialization/lint` reports no error, other than a `missing-entity` error
  for an entity that this instance has. Responds 400 when the archive holds no directory of serialization data, or more
  than one; and 422 when it cannot be unpacked, when a file cannot be read, when two files hold one entity, or when a
  transform, card, segment or measure test, or a transform or fixture that one names, does not match the schema of its
  model.

  Parameters:
  - `file`: archive encoded as `multipart/form-data` (required).
  - `tests`: a JSON array of the entity ids of the tests to run, such as `[\"abc\",\"def\"]` (optional). Without it,
    every test of the archive runs. With it, only those tests run, each once, and an entity id that no test of the
    archive has is `missing`. Their transforms and fixtures still resolve against the whole archive. An empty array,
    or a value that is not a JSON array of strings, is a 400.
  - `health`: `true` to also plant bugs (optional). It needs the `data-test-quality` feature besides the
    `transforms-testing` feature that this endpoint needs. Without it, the request is a 402 and no test runs. For each
    transform the transform tests ran against, up to 30 one-edit mutants of its SQL, none of them saved, each run
    against those tests on the database, and `health` reports which the tests caught, with a diff per mutant and the
    catch rate. That is up to 31 more runs of each test, one of them on the unchanged SQL. Each run is rolled back where
    the database has transactions, but what a rollback does not undo stays, such as the values of a sequence, or what a
    function writes through another connection; an edited query can call such a function for rows for which the original
    does not. An `sql` input that commits its changes commits them each time. A transform whose tests did not all pass,
    or whose query is not SQL, gets the reason instead. Cards, segments and measures get no health entry. No bug is
    planted inside a recursive `WITH`. The database stops a mutant's run of a test after ten times the longest run on
    the unchanged SQL, at least 5 and at most 30 seconds, and the mutant is `invalid`, unless a test caught it. After
    two mutants with a run that reached the limit and caught nothing itself, no more are planted, unless none was left,
    and the transform gets the reason `time-budget`. The run on the unchanged SQL, as Metabase's parser writes it, is
    stopped after 30 seconds, and the transform then gets the reason `control-not-green`. A run executes the SQL twice,
    so a query that takes half the limit can reach it. On a database whose driver takes no statement timeout, which is
    ClickHouse, no bug is planted, and the reason is `mutants-failed`. Health starts no run after the first 240 seconds
    of the request; a transform not measured by then gets the reason `time-budget` too. A run in flight then finishes,
    and nothing limits the tests' own runs but the query timeout of each statement, so the response can still come after
    a client's 290-second deadline, and that client gets no result. With `health=true`, a 200 response without `health`
    comes from a server that does not know the parameter."
  {:multipart true}
  [_route-params
   _query-params
   {:keys [file tests health]} :- [:map {:closed true}
                                   [:file   (mu/with ms/File {:description ".tgz with serialization data"})]
                                   [:health {:optional true :default false}
                                    (mu/with :boolean {:description "plant bugs; needs the data-test-quality feature"})]
                                   [:tests {:optional true}
                                    [:vector {:min           1
                                              :decode/string json-array-or-value
                                              :description   "JSON array of the entity ids of the tests to run"}
                                     ms/NonBlankString]]]
   _request]
  (api/check-superuser)
  (when health
    (premium-features/assert-has-feature :data-test-quality (tru "Data test quality")))
  (let [health-deadline (t/plus (t/instant) (t/millis data-testing.health/time-budget-ms))]
    (try
      (ee.serialization/do-with-unpacked file #(data-testing.adhoc/run-archive! (ee.serialization/ingest-yaml %)
                                                                                {:selection       (or tests :all)
                                                                                 :health?         (boolean health)
                                                                                 :health-deadline health-deadline}))
      (catch Exception e
        (throw (ee.serialization/client-error e))))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/data-test-run` routes."
  (api.macros/ns-handler *ns* +auth))
