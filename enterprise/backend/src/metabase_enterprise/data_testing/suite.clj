(ns metabase-enterprise.data-testing.suite
  "Test suites as the current user sees them: [[member-ref]] is the `[test-type entity-id]` a member names;
  [[saved-tests-by]] finds the saved tests that members name; [[suite-responses]] gives suites as the API returns
  them; [[member-rows]] turns the members a client sends into the rows a suite stores; and [[runs-for-reader]] hides
  from the run history what the reader may not see."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.api.common :as api]
   [metabase.models.interface :as mi]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(def ^:private TestRef
  "A saved test by type and entity id. The type can be one this version does not know."
  [:tuple :keyword :string])

(def ^:private TestKey
  "A saved test by type and either id or entity id."
  [:tuple :keyword [:or ms/PositiveInt :string]])

(mu/defn member-ref :- TestRef
  "The `[test-type entity-id]` of `member`, a suite member or a member outcome of a run."
  [member :- [:or
              ::data-testing.schema/test-suite.member
              ::data-testing.schema/test-suite-run.stored-member
              ::data-testing.schema/test-suite-run.member]]
  ((juxt :test_type :test_entity_id) member))

(mu/defn saved-tests-by :- [:map-of TestKey ::data-testing.schema/saved-test]
  "A map from each of `refs`, `[test-type value]` pairs, to the saved test of that type whose `column` holds that value,
  hydrated with `:can_read`. A pair of a test type this version does not know, or that names no test, is absent."
  [column :- [:enum :id :entity_id]
   refs   :- [:sequential TestKey]]
  (into {}
        (mapcat (fn [[test-type type-refs]]
                  (when-let [model (:model (data-testing.test-type/spec test-type))]
                    (for [saved-test (t2/hydrate (data-testing.db/saved-tests-where model column (into [] (comp (map second) (distinct)) type-refs))
                                                 :can_read)]
                      [[test-type (get saved-test column)] saved-test]))))
        (group-by first refs)))

(def ^:private RunnableAnswer
  "Whether the current user may run a saved test, or what checking it threw."
  [:or :boolean (ms/InstanceOfClass Throwable)])

(defn- runnable-answers-of-type
  "`[ref answer]` for each `[ref saved-test]` of `entries`, saved tests of one type: their `:can_query` hydrated
  together, or, when that throws, each one alone, the answer then being what it throws."
  [entries]
  (try
    (mapv (fn [[ref _] saved-test] [ref (mi/can-query? saved-test)])
          entries
          (t2/hydrate (mapv val entries) :can_query))
    (catch Exception _
      (mapv (fn [[ref saved-test]]
              [ref (try
                     (mi/can-query? (t2/hydrate saved-test :can_query))
                     (catch Exception e
                       e))])
            entries))))

(mu/defn runnable-answers :- [:map-of TestKey RunnableAnswer]
  "A map from each ref of `ref->test`, as [[saved-tests-by]] returns it, to whether the current user may run its saved
  test, or what checking that threw, asked for the tests of each type together."
  [ref->test :- [:map-of TestKey ::data-testing.schema/saved-test]]
  (into {} (mapcat runnable-answers-of-type) (vals (group-by (comp first key) ref->test))))

(mu/defn- subject-tables :- [:map-of TestKey [:maybe ::data-testing.schema/subject-table]]
  "A map from each ref of `ref->test`, as [[saved-tests-by]] returns it, whose test type has a `:table-subject-model`,
  to the Table of its saved test's subject, or nil."
  [ref->test :- [:map-of TestKey ::data-testing.schema/saved-test]]
  (into {}
        (mapcat (fn [[test-type entries]]
                  (when-let [{:keys [subject-key table-subject-model]} (data-testing.test-type/spec test-type)]
                    (when table-subject-model
                      (let [tables (u/index-by :subject_id #(dissoc % :subject_id)
                                               (data-testing.db/subject-tables
                                                table-subject-model
                                                (into [] (comp (map (comp subject-key val)) (distinct)) entries)))]
                        (for [[ref saved-test] entries]
                          [ref (get tables (subject-key saved-test))]))))))
        (group-by (comp first key) ref->test)))

(mu/defn- member-response :- ::data-testing.schema/test-suite.member.response
  "`member` as the current user sees it, given `saved-test`, the test it names, or nil, and `ref->table`, as
  [[subject-tables]] returns it."
  [{:keys [test_type] :as suite-member} :- ::data-testing.schema/test-suite.member
   saved-test                           :- [:maybe ::data-testing.schema/saved-test]
   ref->table                           :- [:map-of TestKey [:maybe ::data-testing.schema/subject-table]]]
  (let [member (select-keys suite-member [:test_type :test_entity_id :position])
        ref    (member-ref suite-member)]
    (cond
      (nil? saved-test)          (assoc member :status :missing)
      (mi/can-read? saved-test)  (cond-> (assoc member
                                                :status     :readable
                                                :test_id    (:id saved-test)
                                                :name       (:name saved-test)
                                                :subject_id (get saved-test (:subject-key (data-testing.test-type/spec test_type))))
                                   (contains? ref->table ref) (assoc :table (get ref->table ref)))
      :else                      (assoc member :status :unreadable))))

(mu/defn suite-responses :- [:sequential ::data-testing.schema/test-suite.response]
  "`suites`, each with its members in order, as the current user sees them, and its newest run as `:last_run`."
  [suites :- [:sequential ::data-testing.schema/test-suite]]
  (let [suite-ids (mapv :id suites)
        members   (data-testing.db/suite-members suite-ids)
        tests     (saved-tests-by :entity_id (mapv member-ref members))
        tables    (subject-tables tests)
        by-suite  (group-by :suite_id members)
        last-runs (u/index-by :suite_id #(dissoc % :suite_id) (data-testing.db/latest-suite-runs suite-ids))]
    (mapv (fn [suite]
            (assoc suite
                   :members  (mapv #(member-response % (get tests (member-ref %)) tables)
                                   (get by-suite (:id suite)))
                   :last_run (get last-runs (:id suite))))
          suites)))

(defn- refuse-member
  "Throw a 400 for a requested member whose `value`, the id or entity id of a `test-type` test, names no test the current
  user can read. The message is the same whether the test is missing or unreadable."
  [test-type value]
  (throw (ex-info (tru "There is no {0} test {1} that you can read." (name test-type) (pr-str value))
                  {:status-code 400})))

(mu/defn member-rows :- [:sequential [:map {:closed true}
                                      [:test_type      ::data-testing.schema/test-type]
                                      [:test_entity_id ms/NanoIdString]]]
  "The rows a suite stores for `requested`, the members a client sent, in order. A member by test id must name a test the
  current user can read. A member by entity id must name such a test, or be in `kept`, the members the suite has now as
  `[test-type entity-id]`, so that a user can keep a member they cannot read or that is missing. Throws a 400 for any
  other member, and for a test named twice."
  [requested :- [:sequential ::data-testing.schema/test-suite.member.request]
   kept      :- [:set TestRef]]
  (let [readable (fn [tests] (into {} (filter (comp mi/can-read? val)) tests))
        by-id    (readable (saved-tests-by :id (into [] (comp (filter :test_id) (map (juxt :test_type :test_id))) requested)))
        by-eid   (readable (saved-tests-by :entity_id (into [] (comp (filter :test_entity_id) (map (juxt :test_type :test_entity_id))) requested)))
        rows     (mapv (fn [{:keys [test_type test_id test_entity_id]}]
                         (if test_id
                           (if-let [saved-test (get by-id [test_type test_id])]
                             {:test_type test_type :test_entity_id (:entity_id saved-test)}
                             (refuse-member test_type test_id))
                           (if (or (contains? kept [test_type test_entity_id])
                                   (contains? by-eid [test_type test_entity_id]))
                             {:test_type test_type :test_entity_id test_entity_id}
                             (refuse-member test_type test_entity_id))))
                       requested)]
    (when-let [repeated (not-empty (data-testing.schema/repeated-tests rows))]
      (throw (ex-info (tru "A test can be in a suite at most once. Named more than once: {0}" (str/join ", " repeated))
                      {:status-code 400})))
    rows))

(mu/defn runs-for-reader :- [:sequential ::data-testing.schema/test-suite-run]
  "`runs` with the `:error` removed from each member unless the member's test exists, the current user may run it, and
  they are an admin or started the suite run. An error can quote SQL and warehouse values that no data permission
  limited. When the permission check throws, the error is withheld. Every member keeps its status."
  [runs :- [:sequential ::data-testing.schema/test-suite-run]]
  (let [refs  (into [] (comp (mapcat :members) (filter :error) (map member-ref) (distinct)) runs)
        tests (saved-tests-by :entity_id refs)
        shown (into #{}
                    (keep (fn [[[test-type :as ref] answer]]
                            (if (instance? Throwable answer)
                              (log/warnf answer "Could not check whether the user may run %s test %s"
                                         (name test-type) (:id (get tests ref)))
                              (when answer ref))))
                    (runnable-answers tests))]
    (mapv (fn [run]
            (let [own? (or (mi/superuser?) (= (:initiated_by run) api/*current-user-id*))]
              (cond-> run
                (seq (:members run))
                (update :members (partial mapv #(cond-> %
                                                  (not (and own? (contains? shown (member-ref %))))
                                                  (dissoc :error)))))))
          runs)))
