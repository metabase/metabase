(ns metabase-enterprise.data-testing.schema
  "The shapes a data test is written in, and the only gate they pass: each schema explains its own
  refusals, so a caller reads what to fix from the explanation rather than from a hand-written check."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [malli.core :as mc]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.models.schema :as models.schema]
   [metabase.util.i18n :refer [deferred-tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(mu/defn- unknown-dispatch :- fn?
  "An `:error/fn` for a `:multi` dispatching on `dispatch-key`: says what the value named and what the schema
  knows, where Malli would say only \"invalid dispatch value\"."
  [dispatch-key :- :keyword]
  (fn [{:keys [schema value]} _options]
    (let [known (str/join ", " (sort (map (comp name first) (mc/children schema))))]
      (if (map? value)
        (str "unknown " (name dispatch-key) " " (pr-str (get value dispatch-key)) ", must be one of: " known)
        (str "must be a map whose " (name dispatch-key) " is one of: " known)))))

(defn- rows-match-columns?
  "Whether every row of a `rows` value carries a value for each declared column and none besides, which is nothing to
  answer when no column is declared -- the columns have their own schema to fail."
  [{:keys [columns rows]}]
  (let [declared (into #{} (map :name) (when (sequential? columns) columns))]
    (or (empty? declared)
        (not (sequential? rows))
        (every? (fn [row] (and (map? row) (= declared (set (keys row))))) rows))))

(defn- rows-match-columns-message
  "What the first row that does not carry exactly its declared columns got wrong."
  [{{:keys [columns rows]} :value} _options]
  (let [declared (into #{} (map :name) (when (sequential? columns) columns))
        rows     (when (sequential? rows) rows)
        offender (first (remove (fn [row] (and (map? row) (= declared (set (keys row))))) rows))
        offender (if (map? offender) offender {})
        missing  (sort (map pr-str (remove (set (keys offender)) declared)))
        extra    (sort (map pr-str (remove declared (keys offender))))]
    (str "every row must carry exactly the declared columns"
         (when (seq missing) (str "; missing " (str/join ", " missing)))
         (when (seq extra) (str "; not declared: " (str/join ", " extra))))))

(mr/def ::table
  "A table read by the query under test, by schema and name."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:schema {:optional true} [:maybe ::lib.schema.common/non-blank-string]]
   [:name   ::lib.schema.common/non-blank-string]])

(mr/def ::column
  "A column of inline test data, with the type its cells are cast to.

  A cast target, which on some engines is not a type name the warehouse ever reports: MySQL takes
  `SIGNED` and reports `BIGINT`."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:name      ::lib.schema.common/non-blank-string]
   [:cast_type ::lib.schema.common/non-blank-string]])

(mr/def ::result-column
  "A column reported by a test run, with its database native type. Either can be empty; SQL Server gives an unaliased
  expression an empty name."
  [:map {:closed true}
   [:name          :string]
   [:database_type :string]])

(mr/def ::row
  "A row of inline test data, keyed by column name, with `:string` first so request decoding keeps every cell as sent."
  (ms/string-keyed-map [:maybe [:or :string :boolean number?]]))

(mr/def ::sql-data
  "Test data returned by a SQL query run against the Database of the query under test."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:format {:decode/normalize lib.schema.common/normalize-keyword} [:= :sql]]
   [:sql    ::lib.schema.common/non-blank-string]])

(mr/def ::rows-data
  "Test data written out in the request: the columns, with the type each is cast to, and the rows.

  A row's keys are the declared column names, exactly: the query reads each row by those names, so a key that names
  no column would be dropped and a column a row leaves out would become a null cell, neither of which the author
  asked for."
  [:and
   [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
    [:format  {:decode/normalize lib.schema.common/normalize-keyword} [:= :rows]]
    [:columns [:sequential {:min 1} ::column]]
    [:rows    [:sequential ::row]]]
   [:fn {:error/fn rows-match-columns-message} rows-match-columns?]])

(mr/def ::fixture-data
  "Test data from a saved test fixture, named by the fixture's entity id. A run reads the fixture's columns and rows as
  it reads the same rows written in the test."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:format     {:decode/normalize lib.schema.common/normalize-keyword} [:= :fixture]]
   [:fixture_id ::lib.schema.common/non-blank-string]])

(mr/def ::input
  "An input table of the query under test, replaced with test data."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :format)
           :error/fn         (unknown-dispatch :format)}
   [:fixture [:merge [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case} [:table ::table]] ::fixture-data]]
   [:sql  [:merge [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case} [:table ::table]] ::sql-data]]
   [:rows [:merge [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case} [:table ::table]] ::rows-data]]])

(mr/def ::inputs
  "Test data for the tables the query under test reads or modifies. Every such table needs one, and an input for
  any other table is refused."
  [:sequential ::input])

(mr/def ::fixture-columns
  "The columns of a test fixture, each with the type its cells are cast to."
  [:sequential {:min 1} ::column])

(mr/def ::fixture-row-list
  "The rows of a test fixture, each keyed by column name."
  [:sequential ::row])

(def ^:private rows-match
  "The check that every row carries exactly the declared columns."
  [:fn {:error/fn rows-match-columns-message} rows-match-columns?])

(mr/def ::fixture-rows
  "The columns and rows of a test fixture. Every row carries exactly the declared columns."
  [:and
   [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
    [:columns ::fixture-columns]
    [:rows    ::fixture-row-list]]
   rows-match])

(def ^:private fixture-format
  "The format of a test fixture: rows, the only one."
  [:= {:decode/normalize lib.schema.common/normalize-keyword} :rows])

(def ^:private fixture-properties
  "The schema of each property of a TestFixture, hydrated and serialized keys included."
  {:id           ms/PositiveInt
   :entity_id    ms/NanoIdString
   :name         ::lib.schema.common/non-blank-string
   :format       fixture-format
   :columns      ::fixture-columns
   :rows         ::fixture-row-list
   :fixture_rows ::fixture-row-list
   :creator_id   ::models.schema/creator-id
   :creator      :metabase.users.schema/user
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :serdes/meta  ::models.schema/external-meta})

(mr/def ::test-fixture.update
  "What an update of a test fixture takes: its `:id` and the keys to change. The write checks the rows against the
  fixture's declared `:columns` after the update."
  (mu/map-of
   fixture-properties
   {:required         [:id]
    :optional-not-nil [:name :format :columns :rows :creator_id]
    :optional         [:entity_id]}))

(mr/def ::test-fixture.update-request
  "What a client sends to update a test fixture: an update without the `:id`, the creator or the entity id. Omitted
  fields are left unchanged."
  (mu/map-of
   fixture-properties
   {:optional-not-nil [:name :format :columns :rows]}))

(mr/def ::test-fixture.request
  "What a client sends to create a test fixture: an update request with its name, columns and rows. Every row carries
  exactly the declared columns."
  [:and
   (mu/map-of
    fixture-properties
    {:required         [:name :columns :rows]
     :optional-not-nil [:format]})
   rows-match])

(mr/def ::test-fixture.create
  "What creating a test fixture takes: an update without the `:id`, with its name, columns, rows and creator, and the
  entity id of an import. Every row carries exactly the declared columns."
  [:and
   (mu/map-of
    fixture-properties
    {:required         [:name :columns :rows :creator_id]
     :optional-not-nil [:format]
     :optional         [:entity_id]})
   rows-match])

(mr/def ::test-fixture
  "A saved test fixture: rows for one table, which any number of tests use as the data of an input. It names no table;
  the input that uses it does."
  (mu/map-of
   fixture-properties
   {:required [:id :entity_id :name :format :columns :rows :creator_id :created_at :updated_at]}))

(mr/def ::stored-test-fixture
  "A TestFixture row as the app DB holds it, with its rows under `:fixture_rows`."
  (mu/map-of
   fixture-properties
   {:required [:id :entity_id :name :format :columns :fixture_rows :creator_id :created_at :updated_at]}))

(mr/def ::test-fixture.using-test.table
  "The table of the segment or measure of a test that names a test fixture, nil when that table is gone."
  [:maybe ::subject-table])

(defn- using-test-schema
  [test-type subject-id-schema & details]
  (into [:map {:closed true}
         [:test_type  [:= test-type]]
         [:id         ms/PositiveInt]
         [:name       :string]
         [:subject_id subject-id-schema]]
        details))

(mr/def ::test-fixture.using-test
  "A saved test whose inputs name a test fixture, with the id of the thing it tests. A card test carries the type of
  its card, and a segment or measure test the table of its segment or measure."
  [:multi {:dispatch (comp keyword :test_type)}
   [:transform (using-test-schema :transform ::lib.schema.id/transform)]
   [:action    (using-test-schema :action ::lib.schema.id/action)]
   [:card      (using-test-schema :card ::lib.schema.id/card
                                  [:card_type [:maybe ::lib.schema.metadata/card.type]])]
   [:segment   (using-test-schema :segment ::lib.schema.id/segment
                                  [:table ::test-fixture.using-test.table])]
   [:measure   (using-test-schema :measure ::lib.schema.id/measure
                                  [:table ::test-fixture.using-test.table])]])

(mr/def ::test-fixture.usage
  "The saved tests that name a test fixture in an input: those the current user can read, by type and then by name,
  and the number of the others."
  [:map {:closed true}
   [:tests                 [:sequential ::test-fixture.using-test]]
   [:unreadable_test_count ms/IntGreaterThanOrEqualToZero]])

(mr/def ::test-fixture.synced-item
  "A test fixture as remote sync lists it."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:name :string]])

(mr/def ::external-test-fixture
  "A TestFixture as serialization writes it. An import's write refuses rows that do not carry exactly the columns."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc fixture-properties :format [:enum :rows "rows"])
    {:required [:entity_id :name :format :columns :rows :creator_id]
     :optional [:serdes/meta]})])

(mr/def ::expectation.equals
  "A check that the output of the query under test holds exactly the expected rows, over exactly their columns."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :format)
           :error/fn         (unknown-dispatch :format)}
   [:sql  [:merge
           [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
            [:type {:decode/normalize lib.schema.common/normalize-keyword} [:= :equals]]
            [:name ::lib.schema.common/non-blank-string]]
           ::sql-data]]
   [:rows [:merge
           [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
            [:type {:decode/normalize lib.schema.common/normalize-keyword} [:= :equals]]
            [:name ::lib.schema.common/non-blank-string]]
           ::rows-data]]])

(mr/def ::expectation.empty
  "A check that a SQL query returns no rows. The query runs after the query under test. It may read the output of the
  query under test, when there is one, and the tables the test has inputs for, as the query under test left them."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:type {:decode/normalize lib.schema.common/normalize-keyword} [:= :empty]]
   [:name ::lib.schema.common/non-blank-string]
   [:sql  ::lib.schema.common/non-blank-string]])

(mr/def ::expectation
  "A check made after the query under test has run: on its output, when there is one, or on the tables the test has
  inputs for, as the query under test left them."
  [:multi {:decode/normalize lib.schema.common/normalize-map-no-kebab-case
           :dispatch         (comp keyword :type)
           :error/fn         (unknown-dispatch :type)}
   [:equals ::expectation.equals]
   [:empty  ::expectation.empty]])

(mr/def ::expectations
  "The checks made after the query under test has run, on its output, when there is one, and on the tables the test
  has inputs for, as the query under test left them. Names must be unique within a test, case-sensitively."
  [:and
   [:sequential ::expectation]
   [:fn {:error/message "expectation names must be unique within a test"}
    (fn [expectations]
      (let [names (map :name expectations)]
        (or (empty? names) (apply distinct? names))))]])

(mr/def ::parameters
  "The value of each parameter of the subject, by the parameter's id or slug."
  (ms/string-keyed-map [:maybe [:or :string :boolean number?]]))

(defn- ->offset-date-time
  "`x` as an OffsetDateTime when it is one, an ISO-8601 date-time string with an offset, an Instant or a
  ZonedDateTime; otherwise `x` unchanged, for the schema to refuse."
  [x]
  (cond
    (string? x)            (try (t/offset-date-time x) (catch Exception _ x))
    (t/instant? x)         (t/offset-date-time x (t/zone-offset 0))
    (t/zoned-date-time? x) (t/offset-date-time x)
    :else                  x))

(def ^:private now-range
  "The first and last moments a MySQL app DB stores in a `TIMESTAMP` column, the narrowest range of the app DBs."
  [(t/instant "1970-01-01T00:00:01Z") (t/instant "2038-01-19T03:14:07Z")])

(defn- in-now-range?
  "Whether the moment `x` lies in [[now-range]]."
  [x]
  (let [[first-moment last-moment] now-range
        moment                     (t/instant x)]
    (not (or (t/before? moment first-moment) (t/after? moment last-moment)))))

(def ^:private now-offset-message
  "Why a `now` that names no moment is refused."
  (deferred-tru "must be an ISO-8601 date-time with an offset, such as 2026-10-13T00:00:00Z"))

(def ^:private now-range-message
  "Why a `now` outside [[now-range]] is refused."
  (let [[first-moment last-moment] (map str now-range)]
    (deferred-tru "must be from {0} to {1}, inclusive" first-moment last-moment)))

(def ^:private now-quotes-message
  "Why a serialized `now` that is not a string is refused, such as one YAML read as a date."
  (deferred-tru
   "must be a quoted string, such as \"2026-10-13T00:00:00Z\": YAML reads an unquoted date-time as a date"))

(defn- now-error
  "The message for the refused `now` `value`, after decoding: the range message for a moment, else the offset one."
  [{:keys [value]} _]
  ;; A string, so that a message printed with the error, as an import prints it, reads as text.
  (str (if (t/offset-date-time? value) now-range-message now-offset-message)))

(mr/def ::now
  "The moment the subject reads as the current time when a run compiles it: an ISO-8601 date-time with an offset, such
  as `2026-10-13T00:00:00Z`, that every app DB can store. SQL the test's author writes, in inputs and expectations,
  reads the database's own clock."
  ;; One check, so a refused value gets one message, the one for the reason it was refused.
  [:fn
   {:decode/normalize ->offset-date-time
    :json-schema      {:type "string" :format "date-time"}
    :description      (let [[first-moment last-moment] (map str now-range)]
                        (deferred-tru
                         "an ISO-8601 date-time with an offset, from {0} to {1}, inclusive"
                         first-moment last-moment))
    :error/fn         now-error}
   #(and (t/offset-date-time? %) (in-now-range? %))])

(mr/def ::now-string
  "A [[::now]] as serialization writes it: an ISO-8601 date-time string with an offset. YAML reads a date-time written
  without quotes as a `java.util.Date`, at UTC when it has no offset, so the offset can no longer be checked; such a
  value is refused, asking for quotes."
  ;; Each check passes what the other refuses, so a refused value gets one message.
  [:and
   {:json-schema {:type "string" :format "date-time"}}
   [:fn {:error/fn (fn [_ _] (str now-quotes-message))} string?]
   [:fn {:error/fn (fn [error opts] (now-error (update error :value ->offset-date-time) opts))}
    #(or (not (string? %)) (mr/validate ::now (->offset-date-time %)))]])

(def ^:private test-properties
  "The schema of each property of a saved test of any type, hydrated and serialized keys included."
  {:id           ms/PositiveInt
   :entity_id    ms/NanoIdString
   :name         ::lib.schema.common/non-blank-string
   :description  :string
   :inputs       ::inputs
   :expectations ::expectations
   :now          ::now
   :parameters   ::parameters
   :transform_id ::lib.schema.id/transform
   :card_id      ::lib.schema.id/card
   :action_id    ::lib.schema.id/action
   :segment_id   ::lib.schema.id/segment
   :measure_id   ::lib.schema.id/measure
   :transform    :metabase.transforms.schema/transform
   :card         :metabase.queries.schema/card
   :action       :metabase.actions.schema/action
   :segment      :metabase.segments.schema/segment
   :measure      :metabase.measures.schema/measure
   :creator_id   ::models.schema/creator-id
   :created_at   ms/TemporalInstant
   :updated_at   ms/TemporalInstant
   :serdes/meta  ::models.schema/external-meta})

(defn test-create
  "The request to create a test of the subject under `subject-key`, with the `option` `:now` or `:parameters`."
  [subject-key option]
  (mu/map-of
   test-properties
   {:required [subject-key :name :inputs :expectations]
    :optional [:description option]}))

(defn test-update
  "The request to update a test of the subject under `subject-key`, with the `option` `:now` or `:parameters`."
  [subject-key option]
  (mu/map-of
   test-properties
   {:optional-not-nil [subject-key :name :inputs :expectations]
    :optional         [:description option]}))

(defn- saved-test
  "A saved test of the subject under `subject-key`, hydrated under `subject`, with the `option` `:now` or
  `:parameters`."
  [subject-key subject option]
  (mu/map-of
   test-properties
   {:required         [:id]
    :optional-not-nil [:entity_id :name :inputs :expectations subject-key :creator_id :created_at :updated_at]
    :optional         [:description subject option]}))

(mr/def ::transform-test
  "A saved transform test."
  (saved-test :transform_id :transform :now))

(mr/def ::card-test
  "A saved card test."
  (saved-test :card_id :card :now))

(mr/def ::action-test
  "A saved action test."
  (saved-test :action_id :action :parameters))

(mr/def ::segment-test
  "A saved segment test."
  (saved-test :segment_id :segment :now))

(mr/def ::measure-test
  "A saved measure test."
  (saved-test :measure_id :measure :now))

(defn- without-now
  "`snapshot`, a snapshot of a saved test, with a nil `:now` when it has none: a Revision written before its test type
  had `now` has none, and the test read the real clock when the Revision was written."
  [snapshot]
  (cond->> snapshot
    (map? snapshot) (merge {:now nil})))

(mr/def ::transform-test.revision
  "A transform test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :transform_id :now)])

(mr/def ::card-test.revision
  "A card test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :card_id :now)])

(mr/def ::segment-test.revision
  "A segment test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :segment_id :now)])

(mr/def ::action-test.revision
  "An action test as a Revision stores it: its tracked columns."
  (test-update :action_id :parameters))

(mr/def ::measure-test.revision
  "A measure test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :measure_id :now)])

(def ^:private row-now
  "The `now` of a row a write takes, as an import reads it, before the column transform normalizes it: a moment or its
  text."
  [:fn {:error/message "must be a moment or the text of one"}
   #(or (string? %) (instance? java.time.temporal.TemporalAccessor %))])

(def ^:private test-row-properties
  "The [[test-properties]] with the `:now` of a row a write takes."
  (assoc test-properties :now row-now))

(defn- write-create
  "What a write creates a test with: what a client sends, with its `now` as the row gives it, and the creator and
  entity id of the row."
  [subject-key option]
  (mu/map-of
   test-row-properties
   {:required [subject-key :name :inputs :expectations :creator_id]
    :optional [:description option :entity_id]}))

(defn- write-update
  "What a write changes in a test: its `:id` and what a client updates, with its `now` as the row gives it, and the
  creator and entity id of the row."
  [subject-key option]
  (mu/map-of
   test-row-properties
   {:required         [:id]
    :optional-not-nil [subject-key :name :inputs :expectations :creator_id]
    :optional         [:description option :entity_id]}))

(mr/def ::transform-test.update
  "What an update of a transform test takes: its `:id` and the columns to change."
  (write-update :transform_id :now))

(mr/def ::transform-test.create
  "What creating a transform test takes."
  (write-create :transform_id :now))

(mr/def ::card-test.update
  "What an update of a card test takes: its `:id` and the columns to change."
  (write-update :card_id :now))

(mr/def ::card-test.create
  "What creating a card test takes."
  (write-create :card_id :now))

(mr/def ::segment-test.update
  "What an update of a segment test takes: its `:id` and the columns to change."
  (write-update :segment_id :now))

(mr/def ::segment-test.create
  "What creating a segment test takes."
  (write-create :segment_id :now))

(mr/def ::action-test.update
  "What an update of an action test takes: its `:id` and the columns to change."
  (write-update :action_id :parameters))

(mr/def ::action-test.create
  "What creating an action test takes."
  (write-create :action_id :parameters))

(mr/def ::measure-test.update
  "What an update of a measure test takes: its `:id` and the columns to change."
  (write-update :measure_id :now))

(mr/def ::measure-test.create
  "What creating a measure test takes."
  (write-create :measure_id :now))

(mr/def ::saved-test.create
  "What creating a saved test of any subject type takes."
  [:or ::transform-test.create ::card-test.create ::action-test.create ::segment-test.create
   ::measure-test.create])

(mr/def ::saved-test.update
  "What an update of a saved test of any subject type takes."
  [:or ::transform-test.update ::card-test.update ::action-test.update ::segment-test.update
   ::measure-test.update])

(mr/def ::saved-test
  "A saved test of any subject type."
  [:or ::transform-test ::card-test ::action-test ::segment-test ::measure-test])

(mu/defn- with-synced-collection :- vector?
  "`row-schema`, whose `:collection` can also be what hydrating `:effective_ancestors` leaves on a row in no Collection:
  a map with that key alone, without the `:id` of a Collection."
  [row-schema :- :keyword]
  [:merge
   row-schema
   [:map [:collection {:optional true} [:or
                                        :metabase.collections.schema/collection-or-root
                                        [:map {:closed true} [:effective_ancestors [:sequential :any]]]]]]])

(mu/defn- synced-table-subject-test :- vector?
  "The schema `test-schema` of a test as remote sync lists it, its subject of `subject-schema` under `subject-key` with
  its Table and the Table's Collection."
  [test-schema    :- :keyword
   subject-key    :- :keyword
   subject-schema :- :keyword]
  [:merge
   test-schema
   [:map [subject-key {:optional true}
          [:maybe [:merge
                   subject-schema
                   [:map [:table {:optional true}
                          [:maybe (with-synced-collection :metabase.warehouse-schema.schema/table)]]]]]]]])

(mr/def ::transform-test.synced-item
  "A transform test as remote sync lists it."
  [:merge
   ::transform-test
   [:map [:transform {:optional true} [:maybe (with-synced-collection :metabase.transforms.schema/transform)]]]])

(mr/def ::card-test.synced-item
  "A card test as remote sync lists it."
  [:merge
   ::card-test
   [:map [:card {:optional true} [:maybe (with-synced-collection :metabase.queries.schema/card)]]]])

(mr/def ::segment-test.synced-item
  "A segment test as remote sync lists it."
  (synced-table-subject-test ::segment-test :segment :metabase.segments.schema/segment))

(mr/def ::measure-test.synced-item
  "A measure test as remote sync lists it."
  (synced-table-subject-test ::measure-test :measure :metabase.measures.schema/measure))

(mr/def ::run-status
  "The persisted lifecycle state of a test run."
  [:enum {:decode/normalize lib.schema.common/normalize-keyword}
   :started :passed :failed :error :timeout])

(mr/def ::test-type
  "The kind of test a run ran. It selects the table that `test_id` points into."
  [:enum {:decode/normalize lib.schema.common/normalize-keyword}
   :transform :card :action :segment :measure])

(mr/def ::data-test-run
  "A persisted execution of a test of any type. Deleting the test through its model sets `:test_id` to nil. A delete
  that skips model hooks (raw SQL, a database cascade) leaves a `:test_id` that names no test; such a run is never
  listed or shown as `last_run`."
  [:map {:closed true}
   [:id             ms/PositiveInt]
   [:test_type      ::test-type]
   [:test_id        [:maybe ms/PositiveInt]]
   [:initiated_by   [:maybe ::lib.schema.id/user]]
   [:database_id    [:maybe ::lib.schema.id/database]]
   [:start_time     ms/TemporalInstant]
   [:end_time       [:maybe ms/TemporalInstant]]
   [:status         ::run-status]
   [:last_heartbeat ms/TemporalInstant]])

(mr/def ::stored-data-test-run
  "A DataTestRun row of any test type, including a type that this version does not know."
  [:merge
   ::data-test-run
   [:map {:closed true}
    [:test_type :keyword]]])

(mr/def ::user
  "The user who started a run."
  [:map {:closed true}
   [:id          ::lib.schema.id/user]
   [:email       :string]
   [:first_name  [:maybe :string]]
   [:last_name   [:maybe :string]]
   [:common_name {:optional true} [:maybe :string]]])

(mr/def ::data-test-run.response
  "A test run as the API returns it, with the user who started it."
  [:merge
   ::data-test-run
   [:map {:closed true}
    [:initiated_by_user [:maybe ::user]]]])

(mr/def ::data-test-runs.response
  "A page of test runs."
  [:map {:closed true}
   [:data   [:sequential ::data-test-run.response]]
   [:limit  pos-int?]
   [:offset :int]
   [:total  :int]])

(mr/def ::transform-test.response
  "A transform test as the read endpoints return it, with its newest run, `database_refusal` and `can_run`, which mean
  for a transform what `::card-test.response` says they mean for a card."
  [:merge
   ::transform-test
   [:map {:closed true}
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::card-test.response
  "A card test as the read endpoints return it, with its newest run, `database_refusal` and `can_run`.
  `database_refusal` is nil, or the refusal that every run on the card's Database gets for how the Database is
  configured. `can_run` is whether the current user has the permissions that a run needs, the card is not archived,
  `database_refusal` is nil, and the user may read the test fixtures that the inputs name, all of which exist. A run
  of a test with `can_run` true can still be refused for other reasons, such as an input that lacks a column the card
  reads."
  [:merge
   ::card-test
   [:map {:closed true}
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::action-test.response
  "An action test as the read endpoints return it, with its newest run, `database_refusal` and `can_run`, which mean
  for an action what `::card-test.response` says they mean for a card. `database_refusal` also gives the refusal of a
  database with actions turned off or with no writable connection of its own, and `can_run` is also false for an
  action that is not a query action. Neither key accounts for the default login's table privileges: a run of a test
  with `can_run` true can still be refused for a default login that may change a table."
  [:merge
   ::action-test
   [:map {:closed true}
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::subject-table
  "The Table of a segment or measure test's subject, with the Database and schema that a link to it needs."
  [:map {:closed true}
   [:id     ::lib.schema.id/table]
   [:db_id  ::lib.schema.id/database]
   [:schema [:maybe :string]]])

(mr/def ::segment-test.response
  "A segment test as the read endpoints return it, with the Table of its segment, its newest run, `database_refusal`
  and `can_run`. The last two mean for a segment what `::card-test.response` says they mean for a card."
  [:merge
   ::segment-test
   [:map {:closed true}
    [:table            [:maybe ::subject-table]]
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::measure-test.response
  "A measure test as the read endpoints return it, with the Table of its measure, its newest run, `database_refusal`
  and `can_run`. The last two mean for a measure what `::card-test.response` says they mean for a card."
  [:merge
   ::measure-test
   [:map {:closed true}
    [:table            [:maybe ::subject-table]]
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(def ^:private graph-node-creator
  "The creator that the dependency graph hydrates onto a saved test or a test fixture, as a `:map` entry."
  [:creator {:optional true} [:maybe :metabase.users.schema/user]])

(def ^:private graph-node-last-run
  "The newest run that the dependency graph hydrates onto a saved test, as a `:map` entry."
  [:last_run {:optional true} [:maybe ::data-test-run]])

(mr/def ::saved-test.graph-node
  "A saved test of any subject type as the dependency graph reads it: some of its columns, with its creator and its
  newest run when hydrated."
  (into [:or]
        (map (fn [row-schema]
               [:merge row-schema [:map {:closed true} graph-node-creator graph-node-last-run]]))
        [::transform-test ::card-test ::action-test ::segment-test ::measure-test]))

(mr/def ::test-fixture.graph-node
  "A test fixture as the dependency graph reads it: its `:id` and some of its other columns, with its creator when
  hydrated."
  (mu/map-of
   fixture-properties
   {:required         [:id]
    :optional-not-nil [:entity_id :name :format :columns :rows :creator_id :created_at :updated_at]
    :optional         [:creator]}))

(mr/def ::test-suite.member.request
  "A test in a suite, as a client names it: by its type and either its id or its entity id."
  [:and
   [:map {:closed true}
    [:test_type      ::test-type]
    [:test_id        {:optional true} ms/PositiveInt]
    [:test_entity_id {:optional true} ms/NanoIdString]]
   [:fn {:error/message "must have exactly one of test_id and test_entity_id"}
    (fn [member] (= 1 (count (select-keys member [:test_id :test_entity_id]))))]])

(def ^:private suite-properties
  "The schema of each property of a TestSuite, with the key that serialization adds."
  {:id          ms/PositiveInt
   :entity_id   ms/NanoIdString
   :name        ::lib.schema.common/non-blank-string
   :description :string
   :creator_id  ::models.schema/creator-id
   :created_at  ms/TemporalInstant
   :updated_at  ms/TemporalInstant
   :serdes/meta ::models.schema/external-meta})

(mr/def ::test-suite.update
  "What an update of a test suite takes, without its members: its `:id` and the columns to change."
  (mu/map-of
   suite-properties
   {:required         [:id]
    :optional-not-nil [:name]
    :optional         [:description]}))

(mr/def ::test-suite.create
  "What creating a test suite takes, without its members: the columns of an update without the `:id`, its name, creator
  and the entity id of an import."
  (mu/map-of
   suite-properties
   {:required [:name :creator_id]
    :optional [:description :entity_id]}))

(def ^:private suite-member-properties
  "The schema of each property of a TestSuiteMember, with the key that serialization adds."
  {:id             ms/PositiveInt
   :suite_id       ms/PositiveInt
   :test_type      ::test-type
   :test_entity_id ms/NanoIdString
   :position       :int
   :serdes/meta    ::models.schema/external-meta})

(mr/def ::test-suite-member.update
  "What an update of a member of a test suite takes: its `:id` and the columns to change."
  (mu/map-of
   (assoc suite-member-properties :test_type [:or ::test-type :keyword])
   {:required         [:id]
    :optional-not-nil [:suite_id :test_type :test_entity_id :position]}))

(mr/def ::test-suite-member.create
  "A member of a test suite as it is stored: the columns of an update without the `:id`, its suite, its test, by type
  and entity id, and its position."
  (mu/map-of
   suite-member-properties
   {:required [:suite_id :test_type :test_entity_id :position]}))

(mr/def ::test-suite
  "A saved test suite, without its members."
  (mu/map-of
   suite-properties
   {:required [:id :entity_id :name :creator_id :created_at :updated_at]
    :optional [:description]}))

(mr/def ::test-suite.synced-item
  "A test suite as remote sync lists it."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:name :string]])

(mr/def ::test-suite.member
  "A test in a suite, by type and entity id. The test can be missing from this instance. `:test_type` is any keyword,
  as a suite can name a type this version does not know."
  (mu/map-of
   (assoc suite-member-properties :test_type :keyword)
   {:required [:id :suite_id :test_type :test_entity_id :position]}))

(mr/def ::test-suite.member.response
  "A test in a suite as the API returns it. `:status` says whether the test exists and the caller can read it.
  Only a `:readable` member has `:test_id`, `:name` and `:subject_id`, the id of the thing the test checks. The API
  gives `:table` only to readable segment and measure tests: the Table of their segment or measure, or nil when the
  segment, the measure or its Table was deleted during the request."
  [:multi {:dispatch (comp keyword :status)}
   [:readable   [:map {:closed true}
                 [:test_type      :keyword]
                 [:test_entity_id ms/NanoIdString]
                 [:position       :int]
                 [:status         [:= :readable]]
                 [:test_id        ms/PositiveInt]
                 [:name           :string]
                 [:subject_id     ms/PositiveInt]
                 [:table          {:optional true} [:maybe ::subject-table]]]]
   [::mc/default [:map {:closed true}
                  [:test_type      :keyword]
                  [:test_entity_id ms/NanoIdString]
                  [:position       :int]
                  [:status         [:enum :unreadable :missing]]]]])

(mr/def ::test-suite.response
  "A test suite as the API returns it, with its members in order and its newest run. `:last_run` is nil when the suite
  has never run, or when run retention has deleted its runs."
  [:merge
   ::test-suite
   [:map {:closed true}
    [:members  [:sequential ::test-suite.member.response]]
    [:last_run [:maybe ::test-suite.last-run]]]])

(mr/def ::status
  "The outcome of a test run, or of one of its expectations.

  `:error` is an expectation outcome only: that expectation's own query could not be run, while
  the rest of the run completed and still reported."
  [:enum {:decode/normalize lib.schema.common/normalize-keyword} :passed :failed :error])

(mr/def ::expectation-result.base
  "What every expectation result carries: which expectation this is, and how it came out.

  A `:status` of `error` means this one expectation could not be evaluated while the rest of the
  run still reported; `:error` then says why, and nothing else is reported for it."
  [:map {:closed true}
   [:name    :string]
   [:type    :keyword]
   [:status  ::status]
   [:columns {:optional true} [:sequential ::result-column]]
   [:error   {:optional true} [:map {:closed true}
                               [:type    :keyword]
                               [:message :string]]]])

(mr/def ::expectation-result
  "What one expectation found. Each type owns the schema of its own result, registered under the key
  named here."
  [:multi {:dispatch (comp keyword :type)}
   [:equals :metabase-enterprise.data-testing.expectations.equals/result]
   [:empty  :metabase-enterprise.data-testing.expectations.empty/result]])

(mr/def ::run-result
  "The outcome of a test run.

  `:tables` maps each temp table the run created to the table it stood in for."
  [:map {:closed true}
   [:status       ::status]
   [:expectations [:sequential ::expectation-result]]
   [:tables       (ms/string-keyed-map :string)]])

(mr/def ::database-refusal
  "The refusal that every run of a test on a Database gets from the app-DB checks of the Database: the message, and the
  `:error_code` naming the refusal."
  [:map {:closed true}
   [:message     :string]
   [:error_code  :string]
   [:database_id ::lib.schema.id/database]])

(mr/def ::run-refusal
  "A run refused after it started: the message, and the `:error-code` naming the refusal."
  [:map {:closed true}
   [:message    :string]
   [:error-code :string]])

(mr/def ::stored-run-result
  "The run's result or refusal, with string values limited to 1,000 characters, except the names of its expectations.
  If the result exceeds the storage limit, its row samples and cell mismatches are dropped, and the rows dropped are
  added to the `:truncated` of each expectation that has one. If it still exceeds the limit, no result is stored."
  [:or ::run-result ::run-refusal])

(mr/def ::data-test-run.detail
  "One test run with the user who started it. `:can_read_result` indicates whether the caller may read the result.
  `:result` is nil when access is denied or no stored result is available."
  [:merge
   ::data-test-run.response
   [:map {:closed true}
    [:result          [:maybe ::stored-run-result]]
    [:can_read_result :boolean]]])

(mr/def ::test-suite-run.member-status
  "The outcome of one member of a suite run. The suite passes only when every member is `:passed`.

  `:missing`: no test has the member's type and entity id, its type is one this version does not know, or the thing it
  tests is gone. `:forbidden`: the user who ran the suite may not run the test. `:refused`: the test's own run endpoint
  would have refused the run, before or after it started. `:error`: loading the test's subject, checking the user's
  permission, or the run failed for any other reason."
  [:enum {:decode/normalize lib.schema.common/normalize-keyword}
   :passed :failed :refused :error :forbidden :missing])

(mr/def ::test-suite-run.error
  "Why a suite member, or a test of an ad hoc run, did not pass or fail: a message, and the `:error_code` of a
  refusal."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:error_code {:optional true} :string]
   [:message    [:maybe :string]]])

(mr/def ::test-suite-run.stored-member
  "The outcome of one member of a suite run as the run history keeps it: no name and no result, which the reader of the
  history may not be allowed to see."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:test_type        [:keyword {:decode/normalize lib.schema.common/normalize-keyword}]]
   [:test_entity_id   ms/NanoIdString]
   [:position         :int]
   [:status           ::test-suite-run.member-status]
   [:data_test_run_id {:optional true} ms/PositiveInt]
   [:error            {:optional true} ::test-suite-run.error]])

(mr/def ::test-suite-run.stored-members
  "The outcomes of the members of a suite run, in order."
  [:sequential ::test-suite-run.stored-member])

(mr/def ::test-suite-run.member
  "The outcome of one member of a suite run, as the run endpoint returns it to the user who ran it: with the test's id
  and name when that user may read the test, and the test's own run result when the member passed or failed."
  [:merge
   ::test-suite-run.stored-member
   [:map {:closed true}
    [:test_id {:optional true} ms/PositiveInt]
    [:name    {:optional true} :string]
    [:result  {:optional true} ::run-result]]])

(mr/def ::test-suite.last-run
  "The newest run of a test suite."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:status     ::run-status]
   [:start_time ms/TemporalInstant]
   [:end_time   [:maybe ms/TemporalInstant]]])

(mr/def ::test-suite-run
  "A run of a test suite. `:members` is nil while the run is started, and stays nil when it ends in `:error`, or in
  `:timeout` because the process running it stopped. `:suite_id` is nil once the suite is deleted."
  [:map {:closed true}
   [:id             ms/PositiveInt]
   [:status         ::run-status]
   [:start_time     ms/TemporalInstant]
   [:end_time       [:maybe ms/TemporalInstant]]
   [:suite_id       [:maybe ms/PositiveInt]]
   [:initiated_by   [:maybe ::lib.schema.id/user]]
   [:last_heartbeat ms/TemporalInstant]
   [:members        [:maybe ::test-suite-run.stored-members]]])

(mr/def ::test-suite-run.result
  "The outcome of a suite run as the run endpoint returns it. `:status` is `:timeout` when the cluster reaper timed the
  run out while it ran, which happens only when the process running it stopped heartbeating it."
  [:map {:closed true}
   [:id       ms/PositiveInt]
   [:suite_id ms/PositiveInt]
   [:status   [:enum :passed :failed :timeout]]
   [:members  [:sequential ::test-suite-run.member]]])

(mr/def ::test-suite-run.response
  "A run of a suite as the API returns it, with the user who started it."
  [:merge
   ::test-suite-run
   [:map {:closed true}
    [:initiated_by_user [:maybe ::user]]]])

(mr/def ::adhoc-run.content-id
  "The id an ad hoc run gives a card, measure, segment or snippet of the archive."
  [:or ::lib.schema.id/card ::lib.schema.id/measure ::lib.schema.id/segment ::lib.schema.id/native-query-snippet])

(mr/def ::adhoc-run.content-key
  "The `[model entity-id]` of a card, measure, segment or snippet."
  [:tuple :keyword :string])

(mr/def ::adhoc-run.database
  "What an ad hoc run reads of a Database of this instance."
  [:map {:closed true}
   [:id     ::lib.schema.id/database]
   [:name   :string]
   [:engine :keyword]])

(mr/def ::adhoc-run.selection
  "Which tests of an archive an ad hoc run runs: `:all`, or those with the entity ids given, at least one."
  [:or [:= :all] [:sequential {:min 1} ms/NonBlankString]])

(mr/def ::adhoc-run.status
  "The outcome of one test of an ad hoc run. `:passed`, `:failed`: the run happened. `:refused`: the run was refused,
  before or after it started, for a reason that has an `:error_code`, or for missing permission; or the test is of a
  type that ad hoc runs do not run. `:missing`: neither the archive nor the instance has the subject the test names,
  or the archive has no test with an entity id the run was asked for. `:error`: importing the subject, or the run,
  failed for any other reason."
  [:enum :passed :failed :refused :missing :error])

(mr/def ::adhoc-run.test-result
  "The outcome of one test file of an ad hoc run: the test, its file in the archive, the subject it ran against and
  whether that came from the archive or the instance, its status, and the run's result or why there is none."
  [:map {:closed true}
   [:test_type ::test-type]
   [:entity_id :string]
   [:name      :string]
   [:file      :string]
   [:subject   [:map {:closed true}
                [:entity_id :string]
                [:from      [:maybe [:enum :archive :instance]]]]]
   [:status    ::adhoc-run.status]
   [:result    {:optional true} ::run-result]
   [:error     {:optional true} ::test-suite-run.error]])

(mr/def ::adhoc-run.unknown-test
  "The outcome of an entity id an ad hoc run was asked to run and the archive has no test with: missing."
  [:map {:closed true}
   [:entity_id :string]
   [:status    [:= :missing]]
   [:error     ::test-suite-run.error]])

(mr/def ::adhoc-run.result
  "The outcome of one test an ad hoc run was asked for: a test file of the archive, or an entity id it lacks."
  [:or ::adhoc-run.test-result ::adhoc-run.unknown-test])

(mr/def ::adhoc-run.health-subject
  "The transform a health entry is of: its entity id and name, whether the run read it from the archive or this
  instance, and, from the archive, the path of its file."
  [:multi {:dispatch :from}
   [:archive
    [:map {:closed true}
     [:entity_id :string]
     [:name      :string]
     [:from      [:= :archive]]
     [:file      :string]]]
   [:instance
    [:map {:closed true}
     [:entity_id :string]
     [:name      :string]
     [:from      [:= :instance]]]]])

(defn- mutant-verdict
  "The schema of a mutant's verdict, each with exactly its own keys, and with the closed map entries `extra` in every
  branch."
  [extra]
  (let [branch #(into [:map {:closed true}] (concat extra %&))]
    [:multi {:dispatch :verdict}
     [:killed   (branch [:verdict [:= :killed]]
                        [:caught_by [:sequential {:min 1} [:map {:closed true}
                                                           [:test_entity_id :string]
                                                           [:name           :string]
                                                           [:expectations   [:sequential :string]]]]])]
     [:survived (branch [:verdict [:= :survived]])]
     [:invalid  (branch [:verdict [:= :invalid]]
                        [:error [:map {:closed true} [:message [:maybe :string]]]])]]))

(mr/def ::adhoc-run.mutant-verdict
  "Whether a mutant's tests caught it. `:killed`: a test failed; `:caught_by` names each test that failed and its
  expectations that failed. `:survived`: every test passed. `:invalid`: no test failed, and a run was refused or
  failed, or had an expectation that could not be evaluated, as `:error` says; it leaves the catch rate."
  (mutant-verdict []))

(mr/def ::adhoc-run.mutant
  "One mutant of a health entry: its id, `<operator>@<n>`, n the index of the edited node in a pre-order walk of the
  parsed SQL, with `.<k>` when the operator edits that node in more than one way; its operator; a unified diff of the
  transform's SQL against the mutant, both as the parser prints them, so its line numbers are not those of the
  transform's own text; and its verdict, as [[::adhoc-run.mutant-verdict]] states it."
  (mutant-verdict [[:id :string] [:operator :string] [:diff :string]]))

(mr/def ::adhoc-run.health
  "How many one-edit bugs planted in a transform its tests caught. `:measured`: the mutants run; `:enumerated`, how
  many one-edit mutations the SQL has, before the cap and before leaving out any that renders as the SQL itself; each
  verdict's count; and `:catch_rate`, killed over killed and survived, nil when that is 0. `:not_measured`: why there
  is no catch rate; `mutants-failed` is a failure other than a parse error while making the mutants, such as the
  parser's timeout, or a database on which none are made, as it is not sure to stop a run; `time-budget` is a transform
  the request's time for health ran out before it was measured on, or two of whose mutants reached their time limit."
  [:multi {:dispatch :status}
   [:measured
    [:map {:closed true}
     [:subject    ::adhoc-run.health-subject]
     [:tests      [:sequential :string]]
     [:status     [:= :measured]]
     [:enumerated ms/IntGreaterThanOrEqualToZero]
     [:mutants    ms/IntGreaterThanOrEqualToZero]
     [:killed     ms/IntGreaterThanOrEqualToZero]
     [:survived   ms/IntGreaterThanOrEqualToZero]
     [:invalid    ms/IntGreaterThanOrEqualToZero]
     [:catch_rate [:maybe number?]]
     [:results    [:sequential ::adhoc-run.mutant]]]]
   [:not_measured
    [:map {:closed true}
     [:subject ::adhoc-run.health-subject]
     [:tests   [:sequential :string]]
     [:status  [:= :not_measured]]
     [:reason  [:map {:closed true}
                [:code    [:enum "baseline-not-green" "not-native-sql" "unparseable" "mutants-failed"
                           "control-not-green" "time-budget"]]
                [:message :string]]]]]])

(mr/def ::adhoc-run
  "The outcome of an ad hoc run: `:passed` iff every test passed, and each test's result: the test files sorted by
  file, then the entity ids the archive lacks. With health asked for, the health of each transform the tests ran
  against."
  [:map {:closed true}
   [:status  [:enum :passed :failed]]
   [:results [:sequential ::adhoc-run.result]]
   [:health  {:optional true} [:sequential ::adhoc-run.health]]])

(mr/def ::test-suite-runs.response
  "A page of the runs of a suite, each with the user who started it."
  [:map {:closed true}
   [:data   [:sequential ::test-suite-run.response]]
   [:limit  pos-int?]
   [:offset :int]
   [:total  :int]])

(mr/def ::connection
  "A connection from `driver/do-with-test-connection`: a JDBC connection, or the BigQuery client and session that stand
  in for one."
  [:or
   (ms/InstanceOfClass java.sql.Connection)
   [:map {:closed true}
    [:client     (ms/InstanceOfClass Object)]
    [:session-id :string]]])

(defn- external-test
  "An exported test of the subject under `subject-key`, with the `option` `:now` or `:parameters`."
  [subject-key option]
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc test-properties :now ::now-string)
    {:required [:entity_id :name :inputs :expectations subject-key :creator_id]
     :optional [:description option :serdes/meta]})])

(mr/def ::external-transform-test
  "A TransformTest as serialization writes it, with references in place of ids."
  (external-test :transform_id :now))

(mr/def ::external-test-suite-member
  "A TestSuiteMember as serialization writes it, nested in its suite. It names its test by type and entity id, which
  serialization copies as they are: a suite can name a test the importing instance lacks."
  (mu/map-of
   suite-member-properties
   {:required [:test_type :test_entity_id :position]
    :optional [:serdes/meta]}))

(defn repeated-tests
  "The tests that more than one of `members` names, each as \"<test type> test <entity id>\". A member counts only
  when it has both a `:test_type`, a keyword or a string, and a `:test_entity_id`."
  [members]
  (into []
        (keep (fn [[[test-type eid] n]]
                (when (> n 1)
                  (str test-type " test " eid))))
        (frequencies (keep (fn [{:keys [test_type test_entity_id]}]
                             (when (and ((some-fn keyword? string?) test_type) test_entity_id)
                               [(name test_type) test_entity_id]))
                           (when (sequential? members) members)))))

(mr/def ::external-test-suite
  "A TestSuite as serialization writes it, with its members nested in order. A test can be a member at most once."
  [:schema {:registry lib.schema.id/external-registry}
   (mu/map-of
    (assoc suite-properties
           :members [:and {:default []}
                     [:sequential [:ref ::external-test-suite-member]]
                     [:fn {:error/fn (fn [{members :value} _options]
                                       (str "names the same test more than once: "
                                            (str/join ", " (repeated-tests members))))}
                      #(empty? (repeated-tests %))]])
    {:required [:entity_id :name :creator_id :members]
     :optional [:description :serdes/meta]})])

(mr/def ::external-card-test
  "A CardTest as serialization writes it, with references in place of ids."
  (external-test :card_id :now))

(mr/def ::external-action-test
  "An ActionTest as serialization writes it, with references in place of ids."
  (external-test :action_id :parameters))

(mr/def ::external-segment-test
  "A SegmentTest as serialization writes it, with references in place of ids."
  (external-test :segment_id :now))

(mr/def ::external-measure-test
  "A MeasureTest as serialization writes it, with references in place of ids."
  (external-test :measure_id :now))
