(ns metabase-enterprise.data-testing.run-api
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.models :as data-testing.models]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.api.common :as api]
   [metabase.api.macros :as api.macros]
   [metabase.api.routes.common :refer [+auth]]
   [metabase.models.interface :as mi]
   [metabase.permissions.core :as perms]
   [metabase.query-processor.parameters.dates :as params.dates]
   [metabase.request.core :as request]
   [metabase.revisions.core :as revisions]
   [metabase.util.date-2 :as u.date]
   [metabase.util.i18n :refer [tru]]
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

(mu/defn- with-changes :- [:map
                           [:subject_revision_id [:maybe ms/PositiveInt]]
                           [:test_revision_id    [:maybe ms/PositiveInt]]
                           [:subject_changed     [:maybe :boolean]]
                           [:test_changed        [:maybe :boolean]]]
  "`run`, a run of `saved-test`, with `:subject_changed` and `:test_changed` in place of the hashes of what it read,
  and with only the revision ids that the caller may read.

  Each flag says whether what a run reads now, of the subject or of the test and its fixtures, differs from what `run`
  read. Both flags are nil when `run` recorded no hashes. `:test_changed` is also nil for a caller who may not read
  the fixtures the test names. An admin gets the stored revision ids, of pruned Revisions too. For another caller, a
  revision id is nil when the Revision is gone or the caller may not read it; a flag is given with a readable id, or,
  when no id was recorded, when the test still names the subject that the run tested."
  [{test-type :test_type :as run} :- [:map
                                      [:subject_revision_id     [:maybe ms/PositiveInt]]
                                      [:test_revision_id        [:maybe ms/PositiveInt]]
                                      [:subject_definition_hash [:maybe ::data-testing.schema/definition-hash]]
                                      [:test_definition_hash    [:maybe ::data-testing.schema/definition-hash]]]
   saved-test                    :- ::data-testing.schema/saved-test]
  (let [{test-model :model :keys [subject-key]} (data-testing.test-type/spec test-type)
        subject             ((:subject (data-testing.models/saved-test-spec test-model)) (get saved-test subject-key))
        now                 (data-testing.runner/definition-hashes
                              test-type subject saved-test
                              (data-testing.fixture/fixtures-by-entity-id [(:inputs saved-test)]))
        changed?            (fn [k]
                              (when-let [then (get run k)]
                                (not= then (get now k))))
        readable-id         (fn [k]
                              (when-let [id (get run k)]
                                (when (or api/*is-superuser?* (revisions/revision-readable? id))
                                  id)))
        subject-revision-id (readable-id :subject_revision_id)
        test-revision-id    (readable-id :test_revision_id)
        ;; With no recorded Revision there is no snapshot to check, so a flag needs the subject the run tested to be
        ;; the one the caller reads now.
        same-subject?       (= (:subject_id run) (get saved-test subject-key))
        flag?               (fn [recorded-id readable-id]
                              (boolean (or api/*is-superuser?*
                                           readable-id
                                           (and (nil? recorded-id) same-subject?))))]
    (-> run
        (dissoc :subject_id :subject_definition_hash :test_definition_hash)
        (assoc :subject_revision_id subject-revision-id
               :test_revision_id    test-revision-id
               :subject_changed     (when (flag? (:subject_revision_id run) subject-revision-id)
                                      (changed? :subject_definition_hash))
               :test_changed        (when (and (data-testing.fixture/readable-inputs? (:inputs saved-test))
                                               (flag? (:test_revision_id run) test-revision-id))
                                      (changed? :test_definition_hash))))))

(api.macros/defendpoint :get "/:id" :- ::data-testing.schema/data-test-run.detail
  "Get a run with the user who started it and its stored result. The caller needs read access to the run's test. The
  run of a deleted test is not found.

  `:result` is nil and `:can_read_result` false unless the caller may see the result. `:subject_revision_id` and
  `:test_revision_id` name the Revisions of the subject and the test that the run tested. `:subject_changed` and
  `:test_changed` say whether what a run reads of each differs now. When each is nil is described by
  `::data-testing.schema/data-test-run.detail`."
  [{:keys [id]} :- [:map {:closed true}
                    [:id ms/PositiveInt]]]
  (let [{test-type :test_type, test-id :test_id, :as run} (api/check-404 (data-testing.db/test-run id))
        model                                             (:model (data-testing.test-type/spec test-type))]
    (api/check-404 (and model test-id))
    (let [saved-test (api/read-check model test-id)
          readable?  (can-read-result? run saved-test)]
      (-> (api/check-404 (data-testing.db/test-run-detail test-type test-id id readable?))
          (with-changes saved-test)
          (t2/hydrate :initiated_by_user)
          (cond-> (not readable?) (assoc :result nil))
          (assoc :can_read_result readable?)))))

(def ^{:arglists '([request respond raise])} routes
  "`/api/ee/data-test-run` routes."
  (api.macros/ns-handler *ns* +auth))
