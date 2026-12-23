(ns ^{:instrument/args true} metabase-enterprise.data-testing.db
  "Application database queries for the data-testing module. Every function here is a direct Toucan 2 call with no
  additional logic, so no other namespace in the module runs a query itself."
  (:require
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase.actions.core :as actions]
   [metabase.actions.schema :as actions.schema]
   [metabase.app-db.core :as app-db]
   [metabase.collections.models.collection.root :as collection.root]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.measures.schema :as measures.schema]
   [metabase.models.interface :as mi]
   [metabase.queries.schema :as queries.schema]
   [metabase.remote-sync.core :as remote-sync]
   [metabase.remote-sync.schema :as remote-sync.schema]
   [metabase.run-tracking.core :as rt]
   [metabase.segments.schema :as segments.schema]
   [metabase.util :as u]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [toucan2.core :as t2]))

(defn- run-col
  "The column `k` qualified with the DataTestRun table, for queries that join other tables."
  [k]
  (u/qualified-key (t2/table-name :model/DataTestRun) k))

(mu/defn- suite-run-col :- :keyword
  [k :- :keyword]
  (u/qualified-key (t2/table-name :model/TestSuiteRun) k))

(mu/defn- started-later-clause :- vector?
  [col :- ifn?]
  [:or
   [:> :newer.start_time (col :start_time)]
   [:and
    [:= :newer.start_time (col :start_time)]
    [:> :newer.id (col :id)]]])

(mu/defn synced-transform-tests-clause :- [:fn vector?]
  "The clause over the TransformTest table aliased `alias` selecting the tests of the transforms remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :transform_id :model/Transform opts))

(mu/defn synced-card-tests-clause :- [:fn vector?]
  "The clause over the CardTest table aliased `alias` selecting the tests of the cards remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :card_id :model/Card opts))

(mu/defn synced-segment-tests-clause :- [:fn vector?]
  "The clause over the SegmentTest table aliased `alias` selecting the tests of the segments remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :segment_id :model/Segment opts))

(mr/def ::untested-subject
  [:map {:closed true}
   [:id            ms/PositiveInt]
   [:entity_id     ms/NanoIdString]
   [:name          :string]
   [:kind          :string]
   [:collection_id [:maybe ::lib.schema.id/collection]]])

(mr/def ::untested-opts
  [:map {:closed true}
   [:database-ids [:sequential {:min 1} ::lib.schema.id/database]]
   [:synced-only? :boolean]])

(mu/defn- untested :- [:sequential ::untested-subject]
  "The rows of `subject-model`, aliased `subject`, that `testable` selects and no row of `test-model` names in
  `subject-key`, by id, each with the `kind` of entity it is for people: `kind` itself, or the value of the column
  `kind` names. `collection?` says whether the table has a `collection_id`; without one it reads as nil."
  [subject-model :- :keyword
   kind          :- [:or :string :keyword]
   collection?   :- :boolean
   test-model    :- :keyword
   subject-key   :- :keyword
   testable      :- [:fn vector?]
   synced-only?  :- :boolean]
  (mapv #(merge {:collection_id nil :kind kind} %)
        (t2/query {:select   (cond-> [:subject.id :subject.entity_id :subject.name]
                               (keyword? kind) (conj [kind :kind])
                               collection?     (conj :subject.collection_id))
                   :from     [[(t2/table-name subject-model) :subject]]
                   :where    (cond-> [:and
                                      testable
                                      [:not [:exists ^:allow-subquery
                                             {:select [1]
                                              :from   [[(t2/table-name test-model) :saved_test]]
                                              :where  [:= (u/qualified-key :saved_test subject-key) :subject.id]}]]]
                               synced-only? (conj (remote-sync/synced-filter-clause subject-model :subject {:library-synced?    (remote-sync/library-synced?)
                                                                                                            :transforms-synced? (remote-sync/transforms-synced?)})))
                   :order-by [[:subject.id :asc]]})))

(mu/defn untested-transforms :- [:sequential ::untested-subject]
  "The query transforms on the Databases with `database-ids` that have no TransformTest; with `synced-only?`, only the
  ones remote sync syncs."
  [{:keys [database-ids synced-only?]} :- ::untested-opts]
  (untested :model/Transform "transform" true :model/TransformTest :transform_id
            [:and
             [:in :subject.source_type ["native" "mbql"]]
             [:in :subject.source_database_id database-ids]]
            synced-only?))

(mu/defn untested-cards :- [:sequential ::untested-subject]
  "The models and metrics with a query on the Databases with `database-ids` that have no CardTest, leaving out archived
  and internal ones; with `synced-only?`, only the ones remote sync syncs."
  [{:keys [database-ids synced-only?]} :- ::untested-opts]
  (untested :model/Card :subject.type true :model/CardTest :card_id
            [:and
             [:in :subject.type ["model" "metric"]]
             [:= :subject.archived false]
             (mi/non-internal-filter-clause :model/Card :subject)
             [:not= :subject.dataset_query nil]
             [:not= :subject.dataset_query "{}"]
             [:in :subject.database_id database-ids]]
            synced-only?))

(mu/defn- untested-table-subjects :- [:sequential ::untested-subject]
  "The rows of `subject-model` that no row of `test-model` names in `subject-key`, each with `kind` under `:kind`, on
  the active Tables of the Databases with `database-ids`, leaving out archived ones and those whose definition is
  empty; with `synced-only?`, only the ones remote sync syncs."
  [subject-model                       :- :keyword
   kind                                :- :string
   test-model                          :- :keyword
   subject-key                         :- :keyword
   {:keys [database-ids synced-only?]} :- ::untested-opts]
  (untested subject-model kind false test-model subject-key
            [:and
             [:= :subject.archived false]
             [:not= :subject.definition "{}"]
             [:exists ^:allow-subquery {:select [1]
                                        :from   [[(t2/table-name :model/Table) :subject_table]]
                                        :where  [:and
                                                 [:= :subject_table.id :subject.table_id]
                                                 [:= :subject_table.active true]
                                                 [:in :subject_table.db_id database-ids]]}]]
            synced-only?))

(mu/defn untested-segments :- [:sequential ::untested-subject]
  "The segments that have no SegmentTest, of the active Tables of the Databases with `database-ids`, leaving out
  archived ones and those whose definition is empty; with `synced-only?`, only the ones remote sync syncs."
  [opts :- ::untested-opts]
  (untested-table-subjects :model/Segment "segment" :model/SegmentTest :segment_id opts))

(mu/defn untested-measures :- [:sequential ::untested-subject]
  "The measures that have no MeasureTest, of the active Tables of the Databases with `database-ids`, leaving out
  archived ones and those whose definition is empty; with `synced-only?`, only the ones remote sync syncs."
  [opts :- ::untested-opts]
  (untested-table-subjects :model/Measure "measure" :model/MeasureTest :measure_id opts))

(mu/defn databases :- [:sequential [:map
                                    [:id       ::lib.schema.id/database]
                                    [:engine   :keyword]
                                    [:features {:optional true} [:set :keyword]]]]
  "The id and engine of every Database, with the features its driver supports when that driver is loaded: the model
  adds them to a row read with its id and engine."
  []
  (t2/select [:model/Database :id :engine]))

(mu/defn database-default-schemas :- [:sequential [:map
                                                   [:id             ::lib.schema.id/database]
                                                   [:default_schema [:maybe :string]]]]
  "The id and default schema of each of the Databases with `database-ids`."
  [database-ids :- [:sequential ::lib.schema.id/database]]
  (app-db/select-batched #(t2/select [:model/Database :id :default_schema] :id [:in %]) database-ids))

(mu/defn synced-measure-tests-clause :- [:fn vector?]
  "The clause over the MeasureTest table aliased `alias` selecting the tests of the measures remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :measure_id :model/Measure opts))

(mu/defn card-types-of-card-tests :- [:map-of ms/PositiveInt :keyword]
  "The type of the Card of each CardTest with an id in `card-test-ids`, by the CardTest's id."
  [card-test-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched-map
   #(into {}
          (map (juxt :id (comp keyword :type)))
          (t2/query {:select [:test.id :card.type]
                     :from   [[(t2/table-name :model/CardTest) :test]]
                     :join   [[(t2/table-name :model/Card) :card] [:= :card.id :test.card_id]]
                     :where  [:in :test.id %]}))
   card-test-ids))

(mu/defn reported-subject-clause :- [:fn vector?]
  "Whether the saved test in the table aliased `test-alias`, whose `subject-key` column holds the id of a row of
  `subject-model`, a model with an `archived` column, names a subject that is neither archived nor internal content,
  as Honey SQL."
  [subject-model :- :keyword
   subject-key   :- :keyword
   test-alias    :- :keyword]
  [:not [:exists ^:allow-subquery {:select [1]
                                   :from   [[(t2/table-name subject-model) :subject]]
                                   :where  [:and
                                            [:= :subject.id (u/qualified-key test-alias subject-key)]
                                            [:or
                                             [:= :subject.archived true]
                                             [:not (mi/non-internal-filter-clause subject-model :subject)]]]}]])

(mu/defn transform-tests :- [:sequential ::data-testing.schema/transform-test]
  "The TransformTests in name order, only those of the Transform with `:transform-id` when it is given."
  [{:keys [transform-id]} :- [:map {:closed true}
                              [:transform-id {:optional true} [:maybe ::lib.schema.id/transform]]]]
  (t2/select :model/TransformTest (cond-> {:order-by [[:name :asc] [:id :asc]]}
                                    transform-id (assoc :where [:= :transform_id transform-id]))))

(mu/defn saved-tests :- [:sequential ::data-testing.schema/saved-test]
  "Every saved test of `model`."
  [model :- :keyword]
  (t2/select model))

(mu/defn saved-tests-where :- [:sequential ::data-testing.schema/saved-test]
  "The saved tests of `model` whose `column` is one of `values`."
  [model  :- :keyword
   column :- [:enum :id :entity_id]
   values :- [:sequential [:or ms/PositiveInt :string]]]
  (app-db/select-batched #(t2/select model column [:in %]) values))

(mu/defn test-suites :- [:sequential ::data-testing.schema/test-suite]
  "Every TestSuite, in name order."
  []
  (t2/select :model/TestSuite {:order-by [[:name :asc] [:id :asc]]}))

(mu/defn test-suite :- [:maybe ::data-testing.schema/test-suite]
  "The TestSuite with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/TestSuite :id id))

(mu/defn insert-test-suites! :- [:sequential ::data-testing.schema/test-suite]
  "Insert the TestSuite `suites` and return the inserted instances."
  [suites :- [:sequential {:min 1} ::data-testing.schema/test-suite.create]]
  (app-db/insert-returning-instances! :model/TestSuite suites))

(mu/defn test-fixtures :- [:sequential :map]
  "Every TestFixture, in name order, as rows of the table."
  []
  (t2/select :model/TestFixture {:order-by [[:name :asc] [:id :asc]]}))

(mu/defn test-fixture :- [:maybe :map]
  "The TestFixture with `id`, as a row of the table, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/TestFixture :id id))

(mu/defn test-fixture-ids-named :- [:sequential ms/PositiveInt]
  "The ids of the TestFixtures named `fixture-name`."
  [fixture-name :- :string]
  ;; `t2/select-pks-vec` returns nil, not [], when nothing matches.
  (vec (t2/select-pks-vec :model/TestFixture :name fixture-name)))

(mu/defn test-fixtures-by-entity-ids :- [:sequential :map]
  "The TestFixtures with `entity-ids`, as rows of the table: whole rows, or only the `columns` given."
  ([entity-ids :- [:sequential :string]]
   (test-fixtures-by-entity-ids entity-ids nil))
  ([entity-ids :- [:sequential :string]
    columns    :- [:maybe [:sequential :keyword]]]
   (let [model (if columns (into [:model/TestFixture] columns) :model/TestFixture)]
     (app-db/select-batched #(t2/select model :entity_id [:in %]) entity-ids))))

(mu/defn synced-test-fixture-items :- [:sequential ::data-testing.schema/test-fixture.synced-item]
  "The TestFixtures with `ids`, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (app-db/select-batched #(t2/select [:model/TestFixture :id :name] :id [:in %]) ids))

(mu/defn test-suites-by-ids :- [:sequential ::data-testing.schema/test-suite]
  "The TestSuites with `ids`."
  [ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/TestSuite :id [:in %]) ids))

(mu/defn test-suites-for-update :- [:sequential ::data-testing.schema/test-suite]
  "The TestSuites with `ids`, their rows locked in the order of their ids until the transaction ends."
  [ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/select-batched #(t2/select :model/TestSuite :id [:in %]
                                     {:order-by [[:id :asc]] :for :update})
                         (sort (distinct ids))))

(mu/defn update-test-suites!
  "Apply to the TestSuite rows their changes in `updates`, each the `:id` of a row and the columns to change."
  [updates :- [:sequential ::data-testing.schema/test-suite.update]]
  (app-db/update-grouped! :model/TestSuite updates))

(mu/defn touch-test-suites!
  "Set the update time of the TestSuites with `ids` to the database's current time."
  [ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/update-partition-size #(t2/update! :model/TestSuite :id [:in %] {:updated_at [:now]}) ids))

(mu/defn delete-members-of-suites!
  "Delete the members of the TestSuites with `suite-ids`."
  [suite-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/TestSuiteMember :suite_id [:in %]) suite-ids))

(mu/defn insert-suite-members! :- [:sequential ::data-testing.schema/test-suite.member]
  "Insert the TestSuiteMember `rows` and return the inserted instances."
  [rows :- [:sequential {:min 1} ::data-testing.schema/test-suite-member.create]]
  (app-db/insert-returning-instances! :model/TestSuiteMember rows))

(mu/defn update-suite-members!
  "Apply `changes` to the TestSuiteMembers with `ids`."
  [ids     :- [:sequential {:min 1} ms/PositiveInt]
   changes :- (mut/dissoc ::data-testing.schema/test-suite-member.update :id)]
  (app-db/sum-batched app-db/update-partition-size #(t2/update! :model/TestSuiteMember :id [:in %] changes) ids))

(mu/defn delete-suite-members!
  "Delete the TestSuiteMembers with `ids`."
  [ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/TestSuiteMember :id [:in %]) ids))

(mu/defn suite-members-of-tests :- [:sequential ::data-testing.schema/test-suite.member]
  "The members of the TestSuites that name the `test-type` tests with `entity-ids`."
  [test-type  :- ::data-testing.schema/test-type
   entity-ids :- [:sequential {:min 1} :string]]
  (app-db/select-batched #(t2/select :model/TestSuiteMember
                                     :test_type (name test-type)
                                     :test_entity_id [:in %])
                         entity-ids))

(mu/defn suite-members :- [:sequential ::data-testing.schema/test-suite.member]
  "The members of the TestSuites with `suite-ids`, by suite and then position."
  [suite-ids :- [:sequential ms/PositiveInt]]
  (vec (sort-by (juxt :suite_id :position)
                (app-db/select-batched #(t2/select :model/TestSuiteMember
                                                   {:where    [:in :suite_id %]
                                                    :order-by [[:suite_id :asc] [:position :asc]]})
                                       suite-ids))))

(mu/defn insert-suite-run! :- ::data-testing.schema/test-suite-run
  "Insert a started TestSuiteRun of the suite `suite-id` and return it."
  [suite-id     :- ms/PositiveInt
   initiated-by :- [:maybe ::lib.schema.id/user]]
  (t2/insert-returning-instance! :model/TestSuiteRun {:suite_id     suite-id
                                                      :initiated_by initiated-by
                                                      :status       :started}))

(mu/defn finish-started-suite-run! :- :int
  "Set `status`, the end time, and `members` of the TestSuiteRun `run-id` if it is still started. Returns the number of
  rows updated."
  [run-id  :- ms/PositiveInt
   status  :- ::data-testing.schema/run-status
   members :- [:maybe ::data-testing.schema/test-suite-run.stored-members]]
  (t2/update! :model/TestSuiteRun
              :id run-id
              :status "started"
              (cond-> {:status status :end_time [:now]}
                members (assoc :members members))))

(mu/defn add-members-to-ended-suite-run! :- :int
  "Set the `members` of the TestSuiteRun `run-id` if the run has ended. Returns the number of rows updated. The cluster
  reaper ends a run without its members; this sets them afterward."
  [run-id  :- ms/PositiveInt
   members :- ::data-testing.schema/test-suite-run.stored-members]
  (t2/update! :model/TestSuiteRun
              :id run-id
              :status [:not= "started"]
              {:members members}))

(mu/defn suite-runs :- [:sequential ::data-testing.schema/test-suite-run]
  "A page of the runs of the suite `suite-id`, newest first."
  [suite-id :- ms/PositiveInt
   limit    :- ms/PositiveInt
   offset   :- ms/IntGreaterThanOrEqualToZero]
  (t2/select :model/TestSuiteRun {:where    [:= :suite_id suite-id]
                                  :order-by [[:start_time :desc] [:id :desc]]
                                  :limit    limit
                                  :offset   offset}))

(mu/defn expired-suite-run-ids :- [:maybe [:set ms/PositiveInt]]
  "Up to `limit` ids of finished suite runs that started before `cutoff`, or nil if none qualify."
  [cutoff :- ms/TemporalInstant
   limit  :- ms/PositiveInt]
  (t2/select-pks-set [:model/TestSuiteRun :id]
                     {:where [:and
                              [:< :start_time cutoff]
                              [:not= :status "started"]]
                      :limit limit}))

(mu/defn suite-run-count :- :int
  "The number of runs of the suite `suite-id`."
  [suite-id :- ms/PositiveInt]
  (t2/count :model/TestSuiteRun :suite_id suite-id))

(mu/defn suite-run :- [:maybe ::data-testing.schema/test-suite-run]
  "The TestSuiteRun `run-id` of the suite `suite-id`, or nil."
  [suite-id :- ms/PositiveInt
   run-id   :- ms/PositiveInt]
  (t2/select-one :model/TestSuiteRun :id run-id :suite_id suite-id))

(mu/defn- newer-suite-run-exists-clause :- vector?
  []
  [:exists ^:allow-subquery {:select [1]
                             :from   [[(t2/table-name :model/TestSuiteRun) :newer]]
                             :where  [:and
                                      [:= :newer.suite_id (suite-run-col :suite_id)]
                                      (started-later-clause suite-run-col)]}])

(mu/defn latest-suite-runs :- [:sequential [:merge
                                            ::data-testing.schema/test-suite.last-run
                                            [:map {:closed true}
                                             [:suite_id ms/PositiveInt]]]]
  "For each suite in `suite-ids` that has a run, its newest TestSuiteRun by start time and then id."
  [suite-ids :- [:sequential ms/PositiveInt]]
  (app-db/select-batched
   #(t2/select [:model/TestSuiteRun :id :suite_id :status :start_time :end_time]
               {:where [:and
                        [:in :suite_id %]
                        [:not (newer-suite-run-exists-clause)]]})
   suite-ids))

(mu/defn transform-test :- [:maybe ::data-testing.schema/transform-test]
  "The TransformTest with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/TransformTest :id id))

(def ^:private saved-test-model
  "The models of the saved tests."
  [:enum :model/TransformTest :model/CardTest :model/ActionTest :model/SegmentTest :model/MeasureTest])

(mu/defn saved-test-count :- :int
  "The number of saved tests of `model`."
  [model :- saved-test-model]
  (t2/count model))

(mu/defn test-run-count-since :- :int
  "The number of DataTestRuns started at or after `since`."
  [since :- ms/TemporalInstant]
  (t2/count :model/DataTestRun :start_time [:>= since]))

(mu/defn saved-test-ids-of-subjects :- [:sequential ms/PositiveInt]
  "The ids of the tests of `model` whose `subject-column` holds one of `subject-ids`."
  [model          :- saved-test-model
   subject-column :- :keyword
   subject-ids    :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select-pks-vec model subject-column [:in %]) subject-ids))

(mu/defn saved-test-names-of-subjects :- [:sequential [:map [:id ms/PositiveInt] [:name :string]]]
  "The `:id`, `:name` and `subject-column` of each test of `model` whose `subject-column` holds one of `subject-ids`."
  [model          :- saved-test-model
   subject-column :- :keyword
   subject-ids    :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select [model :id :name subject-column] subject-column [:in %]) subject-ids))

(mu/defn saved-test-names-by-ids :- [:sequential [:map [:id ms/PositiveInt] [:name :string]]]
  "The `:id`, `:name` and `subject-column` of each test of `model` with one of `ids`."
  [model          :- saved-test-model
   subject-column :- :keyword
   ids            :- [:sequential ms/PositiveInt]]
  (app-db/select-batched #(t2/select [model :id :name subject-column] :id [:in %]) ids))

(mu/defn- inputs-containing-any-clause :- [:fn vector?]
  "A `:where` clause matching the saved tests whose stored inputs contain one of `texts`, and possibly more: a text is
  a `LIKE` pattern, in which `%` matches any characters and `_` any one character, and on an app DB whose collation
  ignores case, a letter also matches the same letter in the other case."
  [texts :- [:sequential :string]]
  ;; A `:where` clause, since Toucan would read a `:inputs` key-value condition's value as inputs to encode.
  (into [:or] (for [text texts] [:like :inputs (str "%" text "%")])))

(mu/defn saved-tests-with-inputs-containing :- [:sequential [:map
                                                             [:id ms/PositiveInt]
                                                             [:name :string]
                                                             [:inputs ::data-testing.schema/inputs]]]
  "Each saved test of `model` whose stored inputs contain the text `text`, and possibly more, as
  [[inputs-containing-any-clause]] matches."
  [model :- saved-test-model
   text  :- :string]
  (t2/select model {:where (inputs-containing-any-clause [text])}))

(mu/defn saved-test-ids-with-inputs-containing-any :- [:sequential ms/PositiveInt]
  "The ids of the saved tests of `model` whose stored inputs contain one of `texts`, and possibly more, as
  [[inputs-containing-any-clause]] matches."
  [model :- saved-test-model
   texts :- [:sequential :string]]
  (app-db/select-batched #(t2/select-pks-vec model {:where (inputs-containing-any-clause %)}) texts))

(mu/defn delete-suite-members-of-tests! :- :nil
  "Remove the `test-type` tests with `entity-ids` from every TestSuite."
  [test-type  :- ::data-testing.schema/test-type
   entity-ids :- [:sequential {:min 1} :string]]
  (doseq [batch (partition-all app-db/delete-partition-size entity-ids)]
    (t2/delete! :model/TestSuiteMember :test_type (name test-type) :test_entity_id [:in (vec batch)]))
  nil)

(mu/defn clear-test-ids-of-runs! :- :nil
  "Set the test id of the runs of the `test-type` tests with `test-ids` to nil, so that no run names a test after it is
  deleted."
  [test-type :- ::data-testing.schema/test-type
   test-ids  :- [:sequential {:min 1} ms/PositiveInt]]
  (doseq [batch (partition-all app-db/update-partition-size test-ids)]
    (t2/update! :model/DataTestRun :test_type (name test-type) :test_id [:in (vec batch)] {:test_id nil}))
  nil)

(def run-columns
  "Every DataTestRun column except `worktree_id` and the stored result, which can be large."
  [:id :test_type :test_id :initiated_by :database_id :start_time :end_time :status :last_heartbeat])

(def ^:private run-without-result
  "What a read of DataTestRuns selects. The model's default fields drop the result only after the query ran, so a read
  that names no column still loads every result."
  (into [:model/DataTestRun] run-columns))

(mu/defn insert-test-run! :- ::data-testing.schema/data-test-run
  "Insert a started DataTestRun of the `test-type` test `test-id` that reads `database-id`, and return it."
  [test-type    :- ::data-testing.schema/test-type
   test-id      :- ms/PositiveInt
   initiated-by :- [:maybe ::lib.schema.id/user]
   database-id  :- [:maybe ::lib.schema.id/database]]
  (t2/insert-returning-instance! :model/DataTestRun
                                 {:test_type    test-type
                                  :test_id      test-id
                                  :initiated_by initiated-by
                                  :database_id  database-id
                                  :status       :started}))

(mu/defn- test-of-run-exists-clause :- vector?
  "Holds for a DataTestRun whose `test-type` test exists and was created no later than the run started."
  [test-type :- ::data-testing.schema/test-type]
  [:exists ^:allow-subquery {:select [1]
                             :from   [[(t2/table-name (:model (data-testing.test-type/spec test-type))) :the_test]]
                             :where  [:and
                                      [:= :the_test.id (run-col :test_id)]
                                      [:>= (run-col :start_time) :the_test.created_at]]}])

(mu/defn- runs-of-tests-clause :- vector?
  "A clause that holds for a run of one of the `test-type` tests with `test-ids` that started no earlier than its test
  was created."
  [test-type :- ::data-testing.schema/test-type
   test-ids  :- [:set ms/PositiveInt]]
  (if (empty? test-ids)
    [:= [:inline 1] [:inline 0]]
    [:and
     [:= (run-col :test_type) (name test-type)]
     [:in (run-col :test_id) test-ids]
     ;; test_id has no foreign key, so a run can keep the id of a deleted test, and a later test can get the same id.
     ;; The start time tells the runs of the later test from those of the deleted one.
     (test-of-run-exists-clause test-type)]))

(def ^:private RunFilters
  [:map {:closed true}
   [:test-type        ::data-testing.schema/test-type]
   [:test-ids         [:set ms/PositiveInt]]
   [:statuses         {:optional true} [:maybe [:sequential ::data-testing.schema/run-status]]]
   [:started-at-start {:optional true} [:maybe ms/TemporalInstant]]
   [:started-at-end   {:optional true} [:maybe ms/TemporalInstant]]
   [:ended-at-start   {:optional true} [:maybe ms/TemporalInstant]]
   [:ended-at-end     {:optional true} [:maybe ms/TemporalInstant]]])

(mu/defn- run-filter-clause :- vector?
  [{:keys [test-type test-ids statuses started-at-start started-at-end ended-at-start ended-at-end]} :- RunFilters]
  (cond-> [:and (runs-of-tests-clause test-type test-ids)]
    (seq statuses)   (conj [:in :status (map name statuses)])
    started-at-start (conj [:>= :start_time started-at-start])
    started-at-end   (conj [:< :start_time started-at-end])
    ended-at-start   (conj [:>= :end_time ended-at-start])
    ended-at-end     (conj [:< :end_time ended-at-end])))

(mu/defn test-runs :- [:sequential ::data-testing.schema/data-test-run]
  "A page of the DataTestRuns matching `filters`, newest first. Only the runs of the tests in `:test-ids` match, and
  only those that started no earlier than their test was created."
  [filters :- RunFilters
   limit   :- ms/PositiveInt
   offset  :- ms/IntGreaterThanOrEqualToZero]
  (if (<= (count (:test-ids filters)) app-db/select-partition-size)
    (t2/select run-without-result {:where    (run-filter-clause filters)
                                   :order-by [[:start_time :desc] [:id :desc]]
                                   :limit    limit
                                   :offset   offset})
    (->> (app-db/select-batched #(t2/select run-without-result
                                            {:where    (run-filter-clause (assoc filters :test-ids (set %)))
                                             :order-by [[:start_time :desc] [:id :desc]]
                                             :limit    (+ offset limit)})
                                (:test-ids filters))
         (sort-by (juxt :start_time :id) #(compare %2 %1))
         (drop offset)
         (into [] (take limit)))))

(mu/defn test-run :- [:maybe ::data-testing.schema/stored-data-test-run]
  "The DataTestRun with `run-id` without its stored result, or nil."
  [run-id :- ms/PositiveInt]
  (t2/select-one run-without-result :id run-id))

(mu/defn test-run-detail :- [:maybe [:merge
                                     ::data-testing.schema/data-test-run
                                     [:map {:closed true}
                                      [:result {:optional true} [:maybe ::data-testing.schema/stored-run-result]]]]]
  "The run if it belongs to this test and started no earlier than the test was created. Include its result when requested."
  [test-type       :- ::data-testing.schema/test-type
   test-id         :- ms/PositiveInt
   run-id          :- ms/PositiveInt
   include-result? :- :boolean]
  (t2/select-one (cond-> run-without-result include-result? (conj :result))
                 {:where [:and
                          [:= (run-col :id) run-id]
                          (runs-of-tests-clause test-type #{test-id})]}))

(mu/defn test-run-count :- :int
  "The number of DataTestRuns matching `filters`."
  [filters :- RunFilters]
  (transduce (map #(t2/count :model/DataTestRun {:where (run-filter-clause (assoc filters :test-ids (set %)))}))
             +
             0
             (app-db/select-partitions (:test-ids filters))))

(defn- newer-run-exists-clause
  "A run is newer if it started later, or if it started at the same time and has a larger id."
  []
  [:exists ^:allow-subquery {:select [1]
                             :from   [[(t2/table-name :model/DataTestRun) :newer]]
                             :where  [:and
                                      [:= :newer.test_type (run-col :test_type)]
                                      [:= :newer.test_id (run-col :test_id)]
                                      (started-later-clause run-col)]}])

(mu/defn latest-test-runs :- [:sequential ::data-testing.schema/data-test-run]
  "The newest DataTestRun, by start time and then id, of each of the `test-type` tests with `test-ids`, among the runs
  that started no earlier than their test was created."
  [test-type :- ::data-testing.schema/test-type
   test-ids  :- [:set ms/PositiveInt]]
  (app-db/select-batched
   #(t2/select run-without-result
               {:where [:and
                        (runs-of-tests-clause test-type (set %))
                        ;; A newer run starts no earlier than this one, so it passes the start-time guard too.
                        [:not (newer-run-exists-clause)]]})
   test-ids))

(mu/defn users-by-id
  "A map of User id to the id, email, and name of the Users with `user-ids`."
  [user-ids :- [:set ::lib.schema.id/user]]
  (app-db/select-batched-map #(t2/select-pk->fn identity [:model/User :id :email :first_name :last_name]
                                                :id [:in %])
                             user-ids))

(mu/defn finish-started-test-run!
  "Set `status`, the end time and the stored `result` of DataTestRun `run-id` if it is still started."
  [run-id :- ms/PositiveInt
   status :- ::data-testing.schema/run-status
   result :- [:maybe ::data-testing.schema/stored-run-result]]
  (t2/update! :model/DataTestRun
              :id run-id
              :status "started"
              {:status status :end_time [:now] :result result}))

(mu/defn test-run-ids-with-result-before :- [:maybe [:set ms/PositiveInt]]
  "Up to `limit` ids of runs with stored results that started before `cutoff`, or nil if none qualify."
  [cutoff :- ms/TemporalInstant
   limit  :- ms/PositiveInt]
  (t2/select-pks-set [:model/DataTestRun :id]
                     {:where [:and
                              [:< (run-col :start_time) cutoff]
                              [:not= (run-col :result) nil]]
                      :limit limit}))

(mu/defn clear-test-run-results! :- :int
  "Clear the stored results of runs with `run-ids` and return how many results were cleared."
  [run-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/update-partition-size
                      #(t2/update! :model/DataTestRun :id [:in %] :result [:not= nil] {:result nil})
                      run-ids))

(mu/defn delete-test-runs! :- :int
  "Delete the DataTestRuns with `run-ids`, and return how many rows were deleted."
  [run-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/DataTestRun :id [:in %]) run-ids))

(mu/defn delete-test-suite-runs! :- :int
  "Delete the TestSuiteRuns with `suite-run-ids`, and return how many rows were deleted."
  [suite-run-ids :- [:sequential {:min 1} ms/PositiveInt]]
  (app-db/sum-batched app-db/delete-partition-size #(t2/delete! :model/TestSuiteRun :id [:in %]) suite-run-ids))

(mu/defn- test-of-run-gone-clause :- vector?
  "Matches a run with no test id, or one whose test type is known and whose test no longer exists."
  []
  (into [:or [:= (run-col :test_id) nil]]
        (for [test-type (mc/children (mr/resolve-schema ::data-testing.schema/test-type))]
          [:and
           [:= (run-col :test_type) (name test-type)]
           [:not (test-of-run-exists-clause test-type)]])))

(mu/defn expired-test-run-ids :- [:maybe [:set ms/PositiveInt]]
  "Up to `limit` ids of finished runs that started before `cutoff`, or nil if none qualify. The latest run of each test
  is kept unless its test is known to be gone."
  [cutoff :- ms/TemporalInstant
   limit  :- ms/PositiveInt]
  (t2/select-pks-set [:model/DataTestRun :id]
                     {:where [:and
                              [:< (run-col :start_time) cutoff]
                              [:not= (run-col :status) "started"]
                              [:or
                               (test-of-run-gone-clause)
                               (newer-run-exists-clause)]]
                      :limit limit}))

(mu/defn card
  "The Card with `card-id`, or nil."
  [card-id :- ::lib.schema.id/card]
  (t2/select-one :model/Card :id card-id))

(mu/defn cards-by-ids
  "The Cards with `card-ids`."
  [card-ids :- [:sequential ::lib.schema.id/card]]
  (app-db/select-batched #(t2/select :model/Card :id [:in %]) card-ids))

(mu/defn card-test :- [:maybe ::data-testing.schema/card-test]
  "The CardTest with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/CardTest :id id))

(defn- tests-of-subjects
  "The saved tests of `model` in name order, whose `subject-key` column holds the id of a row of `subject-model`: only
  those of the row `subject-id` when it is given, and those of an archived row only when `include-archived?`."
  [model subject-key subject-model subject-id include-archived?]
  (t2/select model {:where    (cond-> [:and]
                                subject-id
                                (conj [:= subject-key subject-id])

                                (not include-archived?)
                                (conj [:not-in subject-key ^:allow-subquery {:select [:id]
                                                                             :from   [(t2/table-name subject-model)]
                                                                             :where  [:= :archived true]}]))
                    :order-by [[:name :asc] [:id :asc]]}))

(mu/defn card-tests :- [:sequential ::data-testing.schema/card-test]
  "The CardTests in name order: only those of the Card with `:card-id` when it is given, and those of archived Cards
  only when `:include-archived?`."
  [{:keys [card-id include-archived?]} :- [:map {:closed true}
                                           [:card-id           {:optional true} [:maybe ::lib.schema.id/card]]
                                           [:include-archived? {:optional true} [:maybe :boolean]]]]
  (tests-of-subjects :model/CardTest :card_id :model/Card card-id include-archived?))

(mu/defn synced-action-tests-clause :- [:fn vector?]
  "The clause over the ActionTest table aliased `alias` selecting the tests of the actions remote sync syncs."
  [alias :- :keyword
   opts  :- ::remote-sync.schema/synced-filter-opts]
  (remote-sync/synced-fk-clause alias :action_id :model/Action opts))

(mu/defn action :- [:maybe ::actions.schema/action]
  "The Action with `action-id`, with the columns of its type, or nil."
  [action-id :- ::lib.schema.id/action]
  (actions/select-action :id action-id))

(mu/defn actions-by-ids :- [:sequential ::actions.schema/action]
  "The Actions with `action-ids`, each with the columns of its type."
  [action-ids :- [:sequential ::lib.schema.id/action]]
  (if (seq action-ids)
    (vec (actions/select-actions-for-ids action-ids))
    []))

(mu/defn action-test :- [:maybe ::data-testing.schema/action-test]
  "The ActionTest with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/ActionTest :id id))

(mu/defn action-tests :- [:sequential ::data-testing.schema/action-test]
  "The ActionTests in name order: only those of the Action with `:action-id` when it is given, and those of archived
  Actions only when `:include-archived?`."
  [{:keys [action-id include-archived?]} :- [:map {:closed true}
                                             [:action-id         {:optional true} [:maybe ::lib.schema.id/action]]
                                             [:include-archived? {:optional true} [:maybe :boolean]]]]
  (tests-of-subjects :model/ActionTest :action_id :model/Action action-id include-archived?))

(mu/defn synced-action-test-items :- [:sequential ::data-testing.schema/action-test]
  "The ActionTests with `ids`, as remote sync lists them: each with its Action, in the shape remote sync lists Actions
  in."
  [ids :- [:sequential pos-int?]]
  (let [rows    (app-db/select-batched #(t2/select [:model/ActionTest :id :name :action_id] :id [:in %]) ids)
        actions (when (seq rows)
                  (u/index-by :id ((:synced-items (remote-sync/spec :model/Action))
                                   (into [] (comp (map :action_id) (distinct)) rows))))]
    (mapv (fn [row] (assoc row :action (get actions (:action_id row)))) rows)))

(mu/defn segment
  "The Segment with `segment-id`, or nil."
  [segment-id :- ::lib.schema.id/segment]
  (t2/select-one :model/Segment :id segment-id))

(mu/defn segments-by-ids
  "The Segments with `segment-ids`."
  [segment-ids :- [:sequential ::lib.schema.id/segment]]
  (app-db/select-batched #(t2/select :model/Segment :id [:in %]) segment-ids))

(mu/defn segment-test :- [:maybe ::data-testing.schema/segment-test]
  "The SegmentTest with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/SegmentTest :id id))

(mu/defn segment-tests :- [:sequential ::data-testing.schema/segment-test]
  "The SegmentTests in name order: only those of the Segment with `:segment-id` when it is given, and those of archived
  Segments only when `:include-archived?`."
  [{:keys [segment-id include-archived?]} :- [:map {:closed true}
                                              [:segment-id        {:optional true} [:maybe ::lib.schema.id/segment]]
                                              [:include-archived? {:optional true} [:maybe :boolean]]]]
  (tests-of-subjects :model/SegmentTest :segment_id :model/Segment segment-id include-archived?))

(mu/defn measure
  "The Measure with `measure-id`, or nil."
  [measure-id :- ::lib.schema.id/measure]
  (t2/select-one :model/Measure :id measure-id))

(mu/defn measures-by-ids
  "The Measures with `measure-ids`."
  [measure-ids :- [:sequential ::lib.schema.id/measure]]
  (app-db/select-batched #(t2/select :model/Measure :id [:in %]) measure-ids))

(mu/defn measure-test :- [:maybe ::data-testing.schema/measure-test]
  "The MeasureTest with `id`, or nil."
  [id :- ms/PositiveInt]
  (t2/select-one :model/MeasureTest :id id))

(mu/defn measure-tests :- [:sequential ::data-testing.schema/measure-test]
  "The MeasureTests in name order: only those of the Measure with `:measure-id` when it is given, and those of archived
  Measures only when `:include-archived?`."
  [{:keys [measure-id include-archived?]} :- [:map {:closed true}
                                              [:measure-id        {:optional true} [:maybe ::lib.schema.id/measure]]
                                              [:include-archived? {:optional true} [:maybe :boolean]]]]
  (tests-of-subjects :model/MeasureTest :measure_id :model/Measure measure-id include-archived?))

(mu/defn transform
  "The Transform with `transform-id`, or nil."
  [transform-id :- ::lib.schema.id/transform]
  (t2/select-one :model/Transform :id transform-id))

(mu/defn transforms-by-entity-ids
  "The Transforms with `entity-ids`."
  [entity-ids :- [:sequential :string]]
  (app-db/select-batched #(t2/select :model/Transform :entity_id [:in %]) entity-ids))

(mu/defn existing-tables :- [:set [:tuple ::lib.schema.id/database [:maybe :string] :string]]
  "Of `refs`, each `[db-id schema name]`, those that name a Table on this instance, active or not."
  [refs :- [:sequential [:tuple ::lib.schema.id/database [:maybe :string] :string]]]
  (into #{}
        (map (juxt :db_id :schema :name))
        (app-db/select-batched
         (fn [batch]
           (t2/select [:model/Table :db_id :schema :name]
                      {:where (into [:or]
                                    (map (fn [[db-id schema table-name]]
                                           [:and [:= :db_id db-id] [:= :schema schema] [:= :name table-name]]))
                                    batch)}))
         refs)))

(mu/defn databases-named :- [:sequential ::data-testing.schema/adhoc-run.database]
  "The id, name and engine of each Database whose name is one of `db-names`, without the `:features` that the Database
  model adds."
  [db-names :- [:sequential :string]]
  (mapv #(select-keys % [:id :name :engine])
        (app-db/select-batched #(t2/select [:model/Database :id :name :engine] :name [:in %]) db-names)))

(mu/defn transforms
  "The Transforms with `transform-ids`."
  [transform-ids :- [:sequential ::lib.schema.id/transform]]
  (app-db/select-batched #(t2/select :model/Transform :id [:in %]) transform-ids))

(mu/defn subjects-by-entity-ids :- [:sequential [:or
                                                 ::queries.schema/card
                                                 ::segments.schema/segment
                                                 ::measures.schema/measure]]
  "The Cards, Segments or Measures, of `model`, with `entity-ids`, as a saved test of one reads it."
  [model      :- [:enum :model/Card :model/Segment :model/Measure]
   entity-ids :- [:sequential :string]]
  (app-db/select-batched #(t2/select model :entity_id [:in %]) entity-ids))

(mu/defn content-ids :- [:map-of ::data-testing.schema/adhoc-run.content-key ::data-testing.schema/adhoc-run.content-id]
  "The ids of the rows of this instance among `model+entity-ids`, `[model entity-id]` keys, by those keys."
  [model+entity-ids :- [:maybe [:sequential ::data-testing.schema/adhoc-run.content-key]]]
  (into {}
        (mapcat (fn [[model entity-ids]]
                  (map (juxt (juxt (constantly model) :entity_id) :id)
                       (app-db/select-batched #(t2/select [model :id :entity_id] :entity_id [:in %]) entity-ids))))
        (u/group-by first second model+entity-ids)))

(mu/defn active-table-exists?
  "Whether a Table with `table-id` exists and is active. Sync marks a Table inactive when its table is dropped."
  [table-id :- ::lib.schema.id/table]
  (t2/exists? :model/Table :id table-id :active true))

(mu/defn active-table-ids :- [:set ::lib.schema.id/table]
  "The ids among `table-ids` of the Tables that exist and are active."
  [table-ids :- [:sequential ::lib.schema.id/table]]
  (set (app-db/select-batched #(t2/select-pks-vec :model/Table :id [:in %] :active true) table-ids)))

(mu/defn transform-test-by-entity-id :- [:maybe ::data-testing.schema/transform-test]
  "The TransformTest with `entity-id`, or nil."
  [entity-id :- :string]
  (t2/select-one :model/TransformTest :entity_id entity-id))

(mu/defn synced-transform-test-items :- [:sequential ::data-testing.schema/transform-test.synced-item]
  "The TransformTests with `ids`, with their Transform and its Collection and ancestors, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection :transforms)]
    (-> (app-db/select-batched #(t2/select [:model/TransformTest :id :name :transform_id] :id [:in %]) ids)
        (t2/hydrate [:transform [:collection :effective_ancestors]])
        (->> (mapv (fn [row] (update row :transform #(some-> % (update :collection (fn [collection] (or collection root)))))))))))

(mu/defn synced-test-suite-items :- [:sequential ::data-testing.schema/test-suite.synced-item]
  "The TestSuites with `ids`, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (app-db/select-batched #(t2/select [:model/TestSuite :id :name] :id [:in %]) ids))

(mu/defn synced-card-test-items :- [:sequential ::data-testing.schema/card-test.synced-item]
  "The CardTests with `ids`, with their Card and its Collection and ancestors, as remote sync lists them."
  [ids :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection)]
    (-> (app-db/select-batched #(t2/select [:model/CardTest :id :name :card_id] :id [:in %]) ids)
        (t2/hydrate [:card [:collection :effective_ancestors]])
        (->> (mapv (fn [row] (update row :card #(some-> % (update :collection (fn [collection] (or collection root)))))))))))

(mu/defn- synced-table-subject-test-items :- [:sequential [:or
                                                           ::data-testing.schema/segment-test.synced-item
                                                           ::data-testing.schema/measure-test.synced-item]]
  "The saved tests of `model` with `ids`, each with, under `hydration-key`, the row that its `subject-key` column
  names, with that row's Table and the Table's Collection and ancestors, as remote sync lists them."
  [model         :- :keyword
   subject-key   :- :keyword
   hydration-key :- :keyword
   ids           :- [:sequential pos-int?]]
  (let [root (collection.root/hydrated-root-collection)]
    (-> (app-db/select-batched #(t2/select [model :id :name subject-key] :id [:in %]) ids)
        (t2/hydrate [hydration-key [:table [:collection :effective_ancestors]]])
        (->> (mapv (fn [row]
                     (update row hydration-key
                             (fn [subject]
                               (some-> subject
                                       (update :table #(some-> % (update :collection (fn [collection] (or collection root))))))))))))))

(mu/defn synced-segment-test-items :- [:sequential ::data-testing.schema/segment-test.synced-item]
  "The SegmentTests with `ids`, with their Segment, its Table, and the Table's Collection and ancestors, as remote sync
  lists them."
  [ids :- [:sequential pos-int?]]
  (synced-table-subject-test-items :model/SegmentTest :segment_id :segment ids))

(mu/defn synced-measure-test-items :- [:sequential ::data-testing.schema/measure-test.synced-item]
  "The MeasureTests with `ids`, with their Measure, its Table, and the Table's Collection and ancestors, as remote sync
  lists them."
  [ids :- [:sequential pos-int?]]
  (synced-table-subject-test-items :model/MeasureTest :measure_id :measure ids))

(def ^:private run-model
  "A model of the runs of this module whose rows the run tracking heartbeats and reaps."
  [:enum :model/DataTestRun :model/TestSuiteRun])

(mu/defn heartbeat-started-runs!
  "Set `last_heartbeat` to now on the started `model` runs with `run-ids`, returning the number updated."
  [model   :- run-model
   run-ids :- [:sequential ms/PositiveInt]]
  (t2/query (rt/heartbeat-statement model [:status "started"] :last_heartbeat run-ids)))

(mu/defn set-started-runs-terminal!
  "Apply the `terminal` column values to the started `model` runs with `run-ids`, returning the number updated."
  [model    :- run-model
   run-ids  :- [:sequential ms/PositiveInt]
   terminal :- [:map {:closed true}
                [:status    {:optional true} [:maybe [:or :string :keyword]]]
                [:end_time  {:optional true} [:maybe [:or :string [:= [:now]]]]]
                [:ended_at  {:optional true} [:maybe [:or :string [:= [:now]]]]]
                [:is_active {:optional true} [:maybe :boolean]]
                [:message   {:optional true} [:maybe :string]]]]
  [(app-db/sum-batched app-db/update-partition-size #(first (t2/query (rt/terminal-statement model [:status "started"] % terminal))) run-ids)])

;;; ------------------------------------------------- Dependencies -------------------------------------------------

(mr/def ::active-table
  "A Table as [[active-tables-named]] returns it."
  [:map {:closed true}
   [:id     ::lib.schema.id/table]
   [:db_id  ::lib.schema.id/database]
   [:schema [:maybe :string]]
   [:name   :string]])

(mu/defn active-tables-named :- [:sequential ::active-table]
  "Given `db-ids`, returns those Databases' active Tables whose lower-cased names are among `folded-names`."
  [db-ids       :- [:sequential {:min 1} ::lib.schema.id/database]
   folded-names :- [:sequential {:min 1} :string]]
  (app-db/select-batched-by-keys
   (fn [{:keys [db-ids folded-names]}]
     (t2/select [:model/Table :id :db_id :schema :name]
                :db_id  [:in (vec db-ids)]
                :active true
                {:where [:in [:lower :name] (vec folded-names)]}))
   {:db-ids db-ids :folded-names folded-names}
   [:db-ids :folded-names]))

(mu/defn dependency-saved-test-items :- :map
  "The query of the saved tests of `model` whose subject is among the `entity_id`s that `subject-items` selects, as
  `entity_id`, `name`, and `location`, the subject's name. `subject-key` is the column that holds the subject's id."
  [model         :- :keyword
   subject-key   :- :keyword
   subject-items :- :map]
  {:select [[:saved_test.id :entity_id] [:saved_test.name :name] [:subject_items.name :location]]
   :from   [[(t2/table-name model) :saved_test]]
   :join   [[(vary-meta subject-items assoc :allow-subquery true) :subject_items]
            [:= (u/qualified-key :saved_test subject-key) :subject_items.entity_id]]})

(mu/defn dependency-test-fixture-items :- :map
  "A HoneySQL query that selects every TestFixture, with the columns `entity_id`, `name`, and `location`. Nothing holds
  a fixture, so `location` is null."
  []
  {:select [[:test_fixture.id :entity_id] [:test_fixture.name :name] [nil :location]]
   :from   [[(t2/table-name :model/TestFixture) :test_fixture]]})
