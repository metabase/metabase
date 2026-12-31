(ns metabase-enterprise.data-testing.models
  (:require
   [java-time.api :as t]
   [medley.core :as m]
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.dependencies :as data-testing.dependencies]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.models.data-test-run :as data-testing.models.data-test-run]
   [metabase-enterprise.data-testing.models.test-suite :as test-suite]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.serialization :as data-testing.serialization]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.util :as data-testing.util]
   [metabase.api.common :as api]
   [metabase.app-db.copy-spec :as app-db-copy]
   [metabase.app-db.core :as mdb]
   [metabase.audit-app.core :as audit]
   [metabase.dependencies.core :as dependencies]
   [metabase.eid-translation.spec :as eid-translation]
   [metabase.events.core :as events]
   [metabase.lib.core :as lib]
   [metabase.models.interface :as mi]
   [metabase.premium-features.core :as premium-features :refer [defenterprise]]
   [metabase.query-permissions.core :as query-perms]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.revisions.core :as revisions]
   [metabase.serialization.core :as serialization]
   [metabase.serialization.spec :as serialization.spec]
   [metabase.transforms-base.interface :as transforms-base.i]
   [metabase.transforms.core :as transforms]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.warehouse-schema.core :as warehouse-schema]
   [methodical.core :as methodical]
   [toucan2.core :as t2]))

(methodical/defmethod t2/table-name :model/TransformTest [_model] :transform_test)

;; `::saved-test` is the parent of every saved test model, for the methods they share.
(doto :model/TransformTest
  (derive :metabase/model)
  (derive :hook/worktree-id)
  (derive :hook/entity-id)
  (derive :hook/timestamped?)
  (derive ::saved-test))

(def now-column
  "A Toucan transform for the `now` column of a saved test: a value of [[::data-testing.schema/now]], normalized and
  validated on its way in and normalized on its way out."
  {:in  #(some->> % (lib/normalize ::data-testing.schema/now) (mu/validate-throw ::data-testing.schema/now))
   :out #(some->> % (lib/normalize ::data-testing.schema/now))})

(def now-transform
  "The serialization transform of a saved test's `now`, written in UTC so that a moment exports as the same text on
  every app DB."
  {:export (fn [store batch values opts]
             (serialization/export-dates store batch
                                         (mapv #(some-> % t/instant (t/offset-date-time (t/zone-offset 0))) values)
                                         opts))
   :import serialization/import-dates})

(methodical/defmethod t2/model-for-automagic-hydration [:model/TransformTest :transform]
  [_original-model _k]
  :model/Transform)

(t2/deftransforms :model/TransformTest
  {:now          now-column
   :inputs       (data-testing.util/json-column ::data-testing.schema/inputs)
   :expectations (data-testing.util/json-column ::data-testing.schema/expectations)})

(mu/defn- remove-deleted-tests-from-suites! :- :nil
  "Remove the deleted `test-type` tests with `entity-ids` from every suite, publishing the delete event of their
  members, and do nothing where synced content is read-only."
  [test-type  :- ::data-testing.schema/test-type
   entity-ids :- [:sequential :string]]
  (when-not (or (remote-sync/current-worktree-read-only?) (empty? entity-ids))
    (test-suite/delete-test-suite-members-for-tests! test-type (vec entity-ids))))

(defn- with-last-runs
  "`tests`, saved tests of `test-type`, each with its newest run, or nil, under `:last_run`."
  [test-type tests]
  (if-not (seq tests)
    tests
    (let [id->run (into {}
                        (map (juxt :test_id identity))
                        (data-testing.db/latest-test-runs test-type (into #{} (map :id) tests)))]
      (for [saved-test tests]
        (assoc saved-test :last_run (get id->run (:id saved-test)))))))

;;; ------------------------------------------------- Permissions --------------------------------------------------

(defn can-run-native-query?
  "Whether the current user may run native SQL against the Database with `db-id`, as the input and expectation SQL of a
  test does."
  [db-id]
  (contains? (query-perms/native-query-database-ids [db-id]) db-id))

(defn query-database-id
  "The id of the Database of `query`, a card's, a segment's or a measure's query, or nil when it has none."
  [query]
  (some-> (not-empty query) lib/database-id))

(defn- run-check
  "A predicate on one of `subjects`, which the caller has hydrated with `:can_query`: whether the current user may run
  a test of it. They must be able to run the subject and to run native SQL against its Database, whose id
  `subject->db-id` gives. No one may run a test of it, admins included, when that id is nil or is the audit Database's.
  `permitted-db-ids` gives those of the Databases with given ids that they may run native SQL against."
  [subjects subject->db-id permitted-db-ids]
  (let [permitted (permitted-db-ids (into [] (keep subject->db-id) subjects))]
    #(and (mi/can-query? %)
          (contains? permitted (subject->db-id %)))))

(defn- subject-writable?
  "Whether the current user may edit `subject`, false when there is none."
  [subject]
  (boolean (some-> subject (t2/hydrate :can_write) mi/can-write?)))

(defn- subject-writable-where-read-only?
  "Whether `subject` may take tests where synced content is read-only, which then needs
  that the current user may edit it, as its `:can_write` says, since that refuses a synced subject there."
  [subject]
  (or (not (remote-sync/current-worktree-read-only?))
      (subject-writable? subject)))

(defn- can-create-test?
  "Whether the current user may create a test of `subject`: they may run a test of it, as [[assoc-can-query]] says,
  with `subject->db-id` giving its Database, and may edit it where synced content is read-only."
  [subject subject->db-id]
  (boolean (and subject
                ((run-check [subject] subject->db-id query-perms/native-query-database-ids)
                 (t2/hydrate subject :can_query))
                (subject-writable-where-read-only? subject))))

(defn- comparable
  "`v` as [[changed-keys]] compares it: a moment as its instant, since the app DB can read back another offset."
  [v]
  (cond-> v
    (instance? java.time.OffsetDateTime v) t/instant))

(defn changed-keys
  "The keys of `changes` whose values differ from those of the saved test `current`."
  [current changes]
  (into []
        (remove #(= (comparable (get current %)) (comparable (get changes %))))
        (keys changes)))

(defn- can-update-test?
  "Whether the current user may apply `changes` to the saved `test`, whose subject `subject-key` names and
  `load-subject` loads by id: `writable?` holds; a change to one of the [[data-testing.runner/definition-keys]] needs
  native SQL on the Database, which `subject->db-id` gives, of the subject it has after the change; and a change of
  subject needs [[can-create-test?]] of the new one. A key changes as [[changed-keys]] says."
  [test changes {:keys [subject-key load-subject subject->db-id writable?]}]
  (let [changes?    (set (changed-keys test changes))
        new-subject (delay (some-> (get changes subject-key (get test subject-key)) load-subject))]
    (boolean
     (and writable?
          (cond
            (changes? subject-key)         (can-create-test? @new-subject subject->db-id)
            (some changes? data-testing.runner/definition-keys)
            (some-> @new-subject subject->db-id can-run-native-query?)
            :else                          true)))))

(defn assoc-subject-answers
  "Each of the saved `tests`, nil ones left nil, with under `k` whether the subject its `subject-key` names among
  `subjects` exists and passes `subject-check` once all are hydrated with `subject-k`."
  [tests k {:keys [subject-key subjects subject-k subject-check]}]
  (let [id->subject (u/index-by :id (t2/hydrate subjects subject-k))]
    (for [saved-test tests]
      (when saved-test
        (assoc saved-test k (boolean (some-> (get id->subject (subject-key saved-test)) subject-check)))))))

(defn assoc-can-query
  "Each of the saved `tests`, nil ones left nil, with under `k` whether the current user may run it. They must be able
  to run its subject, as the subject's `:can_query` says, and to run native SQL against the subject's Database, whose
  id `subject->db-id` gives, with a connection to it that is not impersonated. No one may, admins included, when that
  id is nil or is the audit Database's."
  [tests k {:keys [subject-key subjects subject->db-id]}]
  (assoc-subject-answers tests k
                         {:subject-key   subject-key
                          :subjects      subjects
                          :subject-k     :can_query
                          :subject-check (run-check subjects subject->db-id
                                                    data-testing.runner/runnable-database-ids)}))

(defn- with-readable-subjects
  "Add to each of the saved `tests` whether the current user can read its subject, as `:can_read` in its metadata, the
  `subjects` of all the tests loaded together, the subject of a test being the one whose id its `subject-key` holds,
  and none, which no one can read, when it has been deleted."
  [k tests subject-key subjects]
  (let [id->subject (u/index-by :id (t2/hydrate subjects :can_read))]
    (for [saved-test tests]
      (when saved-test
        (vary-meta saved-test assoc k (boolean (some-> (get id->subject (subject-key saved-test)) mi/can-read?)))))))

;;; ------------------------------------------------- Saved tests --------------------------------------------------

(mr/def ::saved-test-spec
  "What the methods and functions shared by the saved-test models need to know about one model."
  [:map {:closed true}
   [:test-type
    {:description "The test type its runs record."}
    ::data-testing.schema/test-type]
   [:subject-key
    {:description "The column that holds the subject's id."}
    :keyword]
   [:subject
    {:description "A function from a subject id to the subject, or nil when there is none."}
    ifn?]
   [:subjects
    {:description "A function from subject ids to the subjects that exist."}
    ifn?]
   [:database-id
    {:description "A function from a subject to the id of the Database a run of its tests sends SQL to, or nil."}
    ifn?]
   [:database-columns
    {:description "The columns of the subject's table whose update can change what `:database-id` returns."}
    [:set :keyword]]
   [:database-columns-via
    {:optional    true
     :description (str "By the type of an entity that the subject depends on, the columns of that entity whose "
                       "update can change what `:database-id` returns.")}
    [:map-of :keyword [:set :keyword]]]
   [:subject-ids-of-databases
    {:description (str "A function from Database ids to the ids of the subjects whose tests' runs send SQL to one of "
                       "those Databases.")}
    ifn?]
   [:validate-test
    {:description (str "A function of a subject id and a test definition that throws the typed refusal of a test "
                       "that could not run.")}
    ifn?]
   [:check-testable
    {:optional    true
     :description (str "A function of a subject, and optionally of a fn of a table id that says which tables are "
                       "active, that throws the typed refusal of a subject no test could run, "
                       "such as a card with no query.")}
    ifn?]
   [:refuses-archived?
    {:optional    true
     :description "True when an edit that leaves the test on an archived subject is refused, whatever it sets."}
    :boolean]
   [:table-subject-model
    {:optional    true
     :description (str "The model of the subject, only for a subject that is defined on exactly one Table: a segment "
                       "or a measure.")}
    [:enum :model/Segment :model/Measure]]
   [:remote-sync-guard?
    {:optional    true
     :description (str "True when, where synced content is read-only, the test's `:can_write` is false for every user, "
                       "and an update needs that it changes no column remote sync exports and that the user may "
                       "edit the subject.")}
    :boolean]])

(def saved-test-spec
  "The `::saved-test-spec` of the saved-test `model`. Every saved-test model derives from `::saved-test` and gives its
  spec once. The methods on `::saved-test` and the functions [[check-edit]] and [[check-revert]] read from the spec
  what differs between the models. A model whose rule is not the shared one defines its own method for that rule."
  data-testing.test-type/saved-test-spec)

(defn- subjects-of
  "The subjects of `saved-tests`, tests of `model`, loaded at once."
  [model saved-tests]
  (let [{:keys [subject-key subjects]} (saved-test-spec model)]
    (subjects (into [] (comp (keep subject-key) (distinct)) saved-tests))))

(methodical/defmethod t2/batched-hydrate [::saved-test :table]
  "Add the Table of each test's subject, for a model whose spec has a `:table-subject-model`."
  [model k saved-tests]
  (let [{:keys [subject-key table-subject-model]} (saved-test-spec model)]
    (if-not table-subject-model
      saved-tests
      (let [subject-ids    (into [] (comp (keep subject-key) (distinct)) saved-tests)
            subject->table (warehouse-schema/table-locations-by-row-id table-subject-model subject-ids)]
        (mapv #(assoc % k (get subject->table (subject-key %))) saved-tests)))))

(methodical/defmethod t2/batched-hydrate [::saved-test :last_run]
  "Add the newest run, or nil, to each saved test."
  [model _k saved-tests]
  (with-last-runs (:test-type (saved-test-spec model)) saved-tests))

(methodical/defmethod t2/batched-hydrate [::saved-test :can_read]
  "Add whether the current user can read the subject of each saved test, loading the subjects at once."
  [model k saved-tests]
  (with-readable-subjects k saved-tests (:subject-key (saved-test-spec model)) (subjects-of model saved-tests)))

(methodical/defmethod t2/batched-hydrate [::saved-test :can_write]
  "Add whether the current user may edit each saved test: they may edit its subject, and the model's remote-sync guard
  does not refuse the write, loading the subjects at once."
  [model k saved-tests]
  (let [{:keys [subject-key remote-sync-guard?]} (saved-test-spec model)
        refused?                                 (boolean (and remote-sync-guard?
                                                               (remote-sync/current-worktree-read-only?)
                                                               (remote-sync/transforms-synced?)))]
    (vec (assoc-subject-answers saved-tests k
                                {:subject-key   subject-key
                                 :subjects      (subjects-of model saved-tests)
                                 :subject-k     :can_write
                                 :subject-check #(and (not refused?) (mi/can-write? %))}))))

(methodical/defmethod t2/batched-hydrate [::saved-test :can_query]
  "Add whether the current user may run each saved test, as [[assoc-can-query]] answers it for the Database a run of
  it sends SQL to, loading the subjects at once."
  [model k saved-tests]
  (let [{:keys [subject-key database-id]} (saved-test-spec model)]
    (vec (assoc-can-query saved-tests k
                          {:subject-key    subject-key
                           :subjects       (subjects-of model saved-tests)
                           :subject->db-id database-id}))))

(defn- database-refusal-fn
  "A function from a subject of a test of `model` to the [[data-testing.runner/database-refusal]] of its Database, or
  nil when it has none, which checks each Database once."
  [model]
  (let [{:keys [test-type database-id]} (saved-test-spec model)
        refusal                         (memoize #(data-testing.runner/database-refusal test-type %))]
    #(some-> % database-id refusal)))

(methodical/defmethod t2/batched-hydrate [::saved-test :database_refusal]
  "Add to each saved test the [[data-testing.runner/database-refusal]] of its subject's Database, or nil."
  [model k saved-tests]
  (let [{:keys [subject-key]} (saved-test-spec model)
        id->subject           (u/index-by :id (subjects-of model saved-tests))
        refusal               (database-refusal-fn model)]
    (into []
          (map #(some-> % (assoc k (some-> (id->subject (subject-key %)) refusal))))
          saved-tests)))

(methodical/defmethod t2/batched-hydrate [::saved-test :can_run]
  "Add whether the current user passes these checks of a run of each saved test: the test's own model answers
  `:can_query` true for it, its subject is not archived, its subject's Database has no
  [[data-testing.runner/database-refusal]], and [[data-testing.fixture/runnable-flags]] accepts its inputs. A
  `:can_query` already on the row is ignored, and a row loaded without its `:inputs` column gets false. A run of a
  test that passes these checks can still be refused for other reasons, such as, for an action test, a Database whose
  default login may change a table, an input that lacks a column the subject reads, or a subject whose query cannot be
  compiled for a test."
  [model k saved-tests]
  (let [{:keys [subject-key]} (saved-test-spec model)
        queried               (vec (t2/hydrate (map #(some-> % (dissoc :can_query)) saved-tests) :can_query))
        queryable?            #(and (:can_query %) (contains? % :inputs))
        id->subject           (u/index-by :id (subjects-of model (filter queryable? queried)))
        refusal               (database-refusal-fn model)
        eligible?             #(and (queryable? %)
                                    (when-let [subject (id->subject (subject-key %))]
                                      (and (not (:archived subject))
                                           (nil? (refusal subject)))))
        eligible-indexes      (into [] (keep-indexed (fn [i queried-test] (when (eligible? queried-test) i))) queried)
        index->runnable?      (zipmap eligible-indexes
                                      (data-testing.fixture/runnable-flags
                                       (mapv #(:inputs (nth queried %)) eligible-indexes)))]
    (into []
          (map-indexed (fn [i saved-test]
                         (some-> saved-test (assoc k (boolean (index->runnable? i))))))
          saved-tests)))

(defmethod mi/can-create? ::saved-test
  [model instance]
  (let [{:keys [subject-key subject database-id]} (saved-test-spec model)]
    (can-create-test? (some-> (subject-key instance) subject) database-id)))

(defmethod mi/can-update? ::saved-test
  [instance changes]
  (let [model                                                        (t2/model instance)
        {:keys [subject-key subject database-id remote-sync-guard?]} (saved-test-spec model)]
    (can-update-test? instance changes
                      {:subject-key    subject-key
                       :load-subject   subject
                       :subject->db-id database-id
                       :writable?      (or (mi/can-write? instance)
                                           (and remote-sync-guard?
                                                (not (remote-sync/synced-changes? model instance changes))
                                                (subject-writable? (some-> (subject-key instance) subject))))})))

;;; ---------------------------------------------------- Writes ----------------------------------------------------

(def ^:private saved-test-topics
  "The lifecycle event topics of each saved test model."
  {:model/TransformTest {:create :event/transform-test-create
                         :update :event/transform-test-update
                         :delete :event/transform-test-delete}
   :model/CardTest      {:create :event/card-test-create
                         :update :event/card-test-update
                         :delete :event/card-test-delete}
   :model/ActionTest    {:create :event/action-test-create
                         :update :event/action-test-update
                         :delete :event/action-test-delete}
   :model/SegmentTest   {:create :event/segment-test-create
                         :update :event/segment-test-update
                         :delete :event/segment-test-delete}
   :model/MeasureTest   {:create :event/measure-test-create
                         :update :event/measure-test-update
                         :delete :event/measure-test-delete}})

(defn- duplicate-name-message
  "The message of a refusal of the name `test-name`, which the test `other-id` already has. Both tests are of one
  subject, of `test-type`."
  [test-type test-name other-id]
  (case test-type
    :transform (tru "This transform already has a test named {0}, with id {1}." test-name other-id)
    :card      (tru "This card already has a test named {0}, with id {1}." test-name other-id)
    :segment   (tru "This segment already has a test named {0}, with id {1}." test-name other-id)
    :measure   (tru "This measure already has a test named {0}, with id {1}." test-name other-id)
    :action    (tru "This action already has a test named {0}, with id {1}." test-name other-id)))

(defn- check-unique-names
  "Throw a 400 with the `:error-code` `<test type>-test.duplicate-name` when one of `written` has the same name as
  another test of its subject: a stored test that is not one of `written`, whose id the message gives, or another of
  `written`. `written` holds the saved tests of `model` as a write leaves them, each with its `:id` when it is stored.
  Names are compared exactly, case and spaces included."
  [model written]
  ;; No unique key backs this, since instances already hold tests that share a name, so two concurrent
  ;; writes can both pass. Add one, after a migration that renames those tests, if that race matters.
  ;; The id in the message is no secret: every caller that reaches this may read the tests of the subject.
  (when (seq written)
    (let [{:keys [test-type subject-key]} (saved-test-spec model)
          subject+name                    (juxt subject-key :name)
          written-ids                     (into #{} (keep :id) written)
          stored                          (remove (comp written-ids :id)
                                                  (data-testing.db/saved-test-names-of-subjects
                                                   model subject-key
                                                   (into [] (comp (map subject-key) (distinct)) written)))
          counts                          (frequencies (map subject+name (concat stored written)))]
      (when-let [taken (m/find-first #(< 1 (counts (subject+name %))) written)]
        (let [test-name (pr-str (:name taken))
              other     (m/find-first #(= (subject+name taken) (subject+name %)) stored)
              message   (if other
                          (duplicate-name-message test-type test-name (str (:id other)))
                          (tru "Two of the tests would be named {0}." test-name))]
          (data-testing.errors/refusing
           (str (name test-type) "-test")
           #(throw (data-testing.errors/ex ::data-testing.errors/duplicate-name message {}))))))))

(defn- renamed-tests
  "The saved tests of `model` that `updates` give a new name or subject, each as `id->stored` holds it with its update
  applied. The rows of one id merge in order, the last value of a column winning, as [[mdb/update-batched!]] writes
  them. Two kinds of test are left out: a test that keeps its name and its subject, so that an edit of a test that
  already shares its name is not refused; and a test that is not stored, which the update does not write."
  [model updates id->stored]
  (let [subject-key (:subject-key (saved-test-spec model))
        id->changes (reduce (fn [acc row] (update acc (:id row) merge row)) {} updates)]
    (for [id    (distinct (map :id updates))
          :let  [changes (id->changes id)
                 stored  (id->stored id)]
          :when (and stored
                     (some #(and (contains? changes %) (not= (get changes %) (get stored %))) [subject-key :name]))]
      (merge (select-keys stored [:id subject-key :name]) (select-keys changes [subject-key :name])))))

(defn- check-renamed-tests
  "Throw as [[check-unique-names]] does when `updates`, each the id of a saved test of `model` and the columns to
  change, leave a test with the same name as another test of its subject. Reads nothing when no row sets the name or
  the subject."
  [model updates]
  (let [subject-key (:subject-key (saved-test-spec model))]
    (when (some #(or (contains? % :name) (contains? % subject-key)) updates)
      (let [ids        (into [] (comp (map :id) (distinct)) updates)
            id->stored (u/index-by :id (data-testing.db/saved-test-names-by-ids model subject-key ids))]
        (check-unique-names model (renamed-tests model updates id->stored))))))

(mu/defn create-saved-tests! :- [:sequential ::data-testing.schema/saved-test]
  "Insert the `rows` of the saved tests of `model` in one transaction, publishing their create event, and return the
  inserted tests. Refused with a 400 when a test would have the same name as another test of its subject. Not checked
  when `opts` has `{:writer :import}`: the source may hold tests that share a name, and an import inserts its new
  tests before it updates the stored ones, so a new test can take a name that a stored test gives up in the same
  import."
  [model :- :keyword
   rows  :- [:sequential ::data-testing.schema/saved-test.create]
   opts  :- :metabase.events.schema/write-opts]
  ;; Once for the whole call, not per batch, so a name repeated across batches is judged as the call leaves it.
  (when-not (= :import (:writer opts))
    (check-unique-names model rows))
  (mdb/create-batched! model rows
                       {:after-create #(events/publish-event! (get-in saved-test-topics [model :create])
                                                              (events/create-event %))}))

(mu/defn update-saved-tests! :- :nil
  "Apply the changes in each of `rows`, the id of a test of `model` and the columns to change, in one transaction,
  publishing their update event. Refused with a 400 when a change of name or subject leaves a test with the same name
  as another test of its subject. Not checked when `opts` has `{:writer :import}`, as for [[create-saved-tests!]]."
  [model :- :keyword
   rows  :- [:sequential ::data-testing.schema/saved-test.update]
   opts  :- :metabase.events.schema/write-opts]
  ;; Once for the whole call, not per batch, so the rows of one test merge across batches as the update writes them.
  (when-not (= :import (:writer opts))
    (check-renamed-tests model rows))
  (mdb/update-batched! model rows
                       {:reread?      true
                        :after-update (fn [updates id->stored id->updated]
                                        (events/publish-event! (get-in saved-test-topics [model :update])
                                                               (events/update-event id->stored updates
                                                                                    (assoc opts :objects id->updated))))}))

(defn- delete-and-publish!
  "Set the test id of the runs of the deleted `test-type` `tests` of `model` to nil and remove them from the suites, then
  publish their delete event."
  [test-type model tests]
  (data-testing.models.data-test-run/clear-test-ids-of-runs! test-type (mapv :id tests))
  (remove-deleted-tests-from-suites! test-type (mapv :entity_id tests))
  (events/publish-event! (get-in saved-test-topics [model :delete]) (events/delete-event tests)))

(mu/defn delete-saved-tests! :- :nil
  "Delete the saved tests of `model`, a `test-type` test, with `ids`, in one transaction, publishing their delete
  event right before the statement, so that a run of a deleted test no longer names it and a suite no longer holds
  it."
  [test-type :- ::data-testing.schema/test-type
   model     :- :keyword
   ids       :- [:sequential ms/PositiveInt]]
  (mdb/delete-batched! model ids {:before-delete #(delete-and-publish! test-type model %)}))

(mu/defn create-transform-tests! :- [:sequential ::data-testing.schema/transform-test]
  "Insert the TransformTests `rows`, returning the inserted tests, each row normalized and validated by the column
  transforms of the model."
  ([rows :- [:sequential ::data-testing.schema/transform-test.create]]
   (create-transform-tests! rows nil))
  ([rows :- [:sequential ::data-testing.schema/transform-test.create]
    opts :- :metabase.events.schema/write-opts]
   (create-saved-tests! :model/TransformTest rows opts)))

(mu/defn update-transform-tests! :- :nil
  "Apply the changes in each of `rows`, the id of a TransformTest and the columns to change, which the column
  transforms of the model normalize and validate, publishing one update event for all."
  ([rows :- [:sequential ::data-testing.schema/transform-test.update]]
   (update-transform-tests! rows nil))
  ([rows :- [:sequential ::data-testing.schema/transform-test.update]
    opts :- :metabase.events.schema/write-opts]
   (update-saved-tests! :model/TransformTest rows opts)))

(mu/defn delete-transform-tests! :- :nil
  "Delete the TransformTests with `ids`."
  [ids :- [:sequential ms/PositiveInt]]
  (delete-saved-tests! :transform :model/TransformTest ids))

(defenterprise delete-transform-tests-for-transforms!
  "Deletes the tests of the transforms with `transform-ids` whatever the token says,
  since the rows outlive the feature."
  :feature :none
  [transform-ids]
  (delete-transform-tests! (data-testing.db/saved-test-ids-of-subjects :model/TransformTest :transform_id (vec transform-ids))))

(defmethod data-testing.test-type/spec :transform [_test-type]
  {:model      :model/TransformTest
   :run-topics {:start   :event/transform-test-run-start
                :timeout :event/transform-test-run-timeout}
   :subject    #(data-testing.db/transform (:transform_id %))
   :untested   data-testing.db/untested-transforms})

;;; -------------------------------------------------- Revisions ---------------------------------------------------

(def ^:private revision-columns
  [:transform_id :name :description :now :inputs :expectations])

(defn- check-revert-available
  "Throw a 402 unless the token has the premium feature that a revert of a saved test needs."
  []
  (premium-features/assert-has-feature :transforms-testing (tru "Transforms Testing")))

(defn- validates-edit?
  "Whether an edit that sets the keys `edited-keys` of a saved test, whose subject `subject-key` names, is checked as
  a new test would be: it sets the subject, or one of the [[data-testing.runner/definition-keys]]."
  [subject-key edited-keys]
  (boolean (some (set (cons subject-key data-testing.runner/definition-keys)) edited-keys)))

(mu/defn check-edit :- :nil
  "Throws the typed refusal of an edit that changes the keys `edited-keys` of a saved test of `model` and leaves it as
  `edited`. An edit that changes the subject or what a run reads is refused when a new test equal to `edited` would
  be. Any other edit is refused when the subject is archived, for a model that refuses tests of an archived subject."
  [model       :- :keyword
   edited      :- :map
   edited-keys :- [:sequential :keyword]]
  (let [{:keys [test-type subject-key subject check-testable refuses-archived?]
         validate-subject-test :validate-test} (saved-test-spec model)]
    (cond
      (validates-edit? subject-key edited-keys)
      (validate-subject-test (subject-key edited) (data-testing.runner/test-definition edited))

      refuses-archived?
      (let [kept (subject (subject-key edited))]
        ;; A new test of an archived subject with no query is refused for having no query; so is this edit.
        (when (and check-testable (:archived kept))
          (check-testable kept))
        (data-testing.subject/check-not-archived test-type kept)))))

(defn check-revert
  "Returns `snapshot`, after refusing a revert of the saved test `id` of `model` to it as an edit to the same state
  would be refused. A revert that changes the subject or what a run reads also needs native SQL on the Database of the
  subject in `snapshot`, as such an edit does, and is refused with a 403 without it."
  [model id _user-id snapshot]
  (check-revert-available)
  (let [{:keys [test-type subject-key subject database-id]} (saved-test-spec model)
        reverted (changed-keys (first (data-testing.db/saved-tests-where model :id [id])) snapshot)]
    (when (validates-edit? subject-key reverted)
      (api/check-403 (some-> (subject (subject-key snapshot)) database-id can-run-native-query?)))
    (data-testing.errors/refusing (str (name test-type) "-test") #(check-edit model snapshot reverted)))
  snapshot)

(defn- revert-transform-test!
  [id _user-id snapshot]
  (update-transform-tests! [(assoc snapshot :id id)] {:writer :revert}))

;;; ---------------------------------------------------- Specs -----------------------------------------------------

(defn- validate-test
  "Throws the typed refusal of a test of the Transform `transform-id` with `definition` that could not run."
  [transform-id definition]
  (data-testing.runner/validate-test :transform (data-testing.db/transform transform-id) definition))

(defmethod saved-test-spec :model/TransformTest [_model]
  {:test-type                :transform
   :subject-key              :transform_id
   :subject                  data-testing.db/transform
   :subjects                 data-testing.db/transforms
   :database-id              transforms-base.i/source-db-id
   :database-columns         #{:source}
   :subject-ids-of-databases transforms/transform-ids-for-source-databases
   :validate-test            validate-test
   :remote-sync-guard?       true})

(defmethod app-db-copy/spec :model/TransformTest [_model]
  {:skip? false})

(defmethod serialization.spec/spec :model/TransformTest [_]
  {:schema              ::data-testing.schema/external-transform-test
   :insert!             #(create-transform-tests! % {:writer :import})
   :update!             #(do (update-transform-tests! % {:writer :import}) %)
   :delete!             delete-transform-tests!
   :copy                [:entity_id :name :description :inputs :expectations]
   :transform           {:transform_id (serialization/fk-transform :model/Transform)
                         :creator_id   serialization/user-transform
                         :now          now-transform}
   :storage-paths       data-testing.serialization/transform-test-storage-paths
   :import-dependencies data-testing.serialization/transform-test-import-dependencies
   :export-dependencies data-testing.serialization/saved-test-export-dependencies})

(defmethod remote-sync/spec :model/TransformTest
  [_model]
  {:synced-items         data-testing.db/synced-transform-test-items
   :synced-filter-clause data-testing.db/synced-transform-tests-clause})

(defmethod eid-translation/spec :model/TransformTest [_model]
  {:names [:transform-test]})

(defmethod revisions/spec :model/TransformTest [_model]
  {:track         revision-columns
   :skip          [:creator_id :entity_id]
   :schema        ::data-testing.schema/transform-test.revision
   :authorize     :snapshot
   :before-revert #(check-revert :model/TransformTest %1 %2 %3)
   :revert!       revert-transform-test!})

(defmethod audit/spec :model/TransformTest [_model]
  {:track          [:transform_id :name :description :now]
   :track-redacted [:creator_id :expectations :inputs]
   :skip           [:entity_id]})

(defmethod dependencies/spec :model/TransformTest [model]
  (data-testing.dependencies/saved-test-spec model (saved-test-spec model)))
