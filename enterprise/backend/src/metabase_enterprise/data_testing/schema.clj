(ns metabase-enterprise.data-testing.schema
  "The shapes a data test is written in, and the only gate they pass: each schema explains its own
  refusals, so a caller reads what to fix from the explanation rather than from a hand-written check."
  (:require
   [clojure.string :as str]
   [java-time.api :as t]
   [malli.core :as mc]
   [malli.util :as mut]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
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
  (let [declared (into #{} (map :name) columns)]
    (or (empty? declared)
        (every? (fn [row] (and (map? row) (= declared (set (keys row))))) rows))))

(defn- rows-match-columns-message
  "What the first row that does not carry exactly its declared columns got wrong."
  [{{:keys [columns rows]} :value} _options]
  (let [declared (into #{} (map :name) columns)
        offender (first (remove (fn [row] (and (map? row) (= declared (set (keys row))))) rows))
        missing  (sort (remove (set (keys offender)) declared))
        extra    (sort (remove declared (keys offender)))]
    (str "every row must carry exactly the declared columns"
         (when (seq missing) (str "; missing " (str/join ", " (map pr-str missing))))
         (when (seq extra) (str "; not declared: " (str/join ", " (map pr-str extra)))))))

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

(mr/def ::test-fixture.update
  "What an update of a test fixture takes: its `:id` and the keys to change. The write checks the rows against the
  fixture's declared `:columns` after the update."
  [:map {:closed true}
   [:id         ms/PositiveInt]
   [:name       {:optional true} ::lib.schema.common/non-blank-string]
   [:format     {:optional true} fixture-format]
   [:columns    {:optional true} ::fixture-columns]
   [:rows       {:optional true} ::fixture-row-list]
   [:creator_id {:optional true} ::lib.schema.id/user]
   [:entity_id  {:optional true} [:maybe :string]]])

(mr/def ::test-fixture.update-request
  "What a client sends to update a test fixture: an update without the `:id`, the creator or the entity id. Omitted
  fields are left unchanged."
  (-> ::test-fixture.update (mut/dissoc :id) (mut/dissoc :creator_id) (mut/dissoc :entity_id)))

(mr/def ::test-fixture.request
  "What a client sends to create a test fixture: an update request with its name, columns and rows. Every row carries
  exactly the declared columns."
  [:and (mut/required-keys ::test-fixture.update-request [:name :columns :rows]) rows-match])

(mr/def ::test-fixture.create
  "What creating a test fixture takes: an update without the `:id`, with its name, columns, rows and creator, and the
  entity id of an import. Every row carries exactly the declared columns."
  [:and (mut/required-keys (mut/dissoc ::test-fixture.update :id) [:name :columns :rows :creator_id]) rows-match])

(def ^:private fixture-fields
  "The fields of a saved test fixture that the app DB and serialization share, as `:map` entries. They are schema forms,
  not schemas, so that `::lib.schema.id/user` resolves in the registry of the schema they go into."
  [[:entity_id  :string]
   [:name       ::lib.schema.common/non-blank-string]
   [:columns    ::fixture-columns]
   [:rows       ::fixture-row-list]
   [:creator_id ::lib.schema.id/user]])

(mr/def ::test-fixture
  "A saved test fixture: rows for one table, which any number of tests use as the data of an input. It names no table;
  the input that uses it does."
  (into [:map {:closed true}
         [:id         ms/PositiveInt]
         [:format     fixture-format]
         [:created_at ms/TemporalInstant]
         [:updated_at ms/TemporalInstant]]
        fixture-fields))

(mr/def ::stored-test-fixture
  "A TestFixture row as the app DB holds it, with its rows under `:fixture_rows`."
  (-> ::test-fixture (mut/dissoc :rows) (mut/assoc :fixture_rows ::fixture-row-list)))

(mr/def ::test-fixture.synced-item
  "A test fixture as remote sync lists it."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:name :string]])

(mr/def ::external-test-fixture
  "A TestFixture as serialization writes it. An import's write refuses rows that do not carry exactly the columns."
  [:schema {:registry lib.schema.id/external-registry}
   (into [:map {:closed true}
          [:format      [:enum :rows "rows"]]
          [:serdes/meta {:optional true} ::models.schema/external-meta]]
         fixture-fields)])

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

(def ^:private subject-keys-with-now
  "The subject keys of the test types that have `now`: those whose table has a `now` column."
  #{:card_id :transform_id :segment_id :measure_id})

(defn- with-now
  "`map-schema`, a closed map schema of a test of the subject under `subject-key`, with an optional `now` entry of
  schema `now-schema` when that test type has `now`."
  [map-schema subject-key now-schema]
  (cond-> map-schema
    (subject-keys-with-now subject-key) (conj [:now {:optional true} [:maybe now-schema]])))

(def ^:private definition
  "A test as a client writes it, without the subject it covers or its `now`."
  [:map {:closed true}
   [:name         ::lib.schema.common/non-blank-string]
   [:description  {:optional true} [:maybe :string]]
   [:inputs       ::inputs]
   [:expectations ::expectations]])

(defn test-create
  "What a client sends to create a test: the id of its subject under `subject-key`, of schema `subject-id-schema`, and
  its `now` of schema `now-schema`."
  ([subject-key subject-id-schema]
   (test-create subject-key subject-id-schema ::now))
  ([subject-key subject-id-schema now-schema]
   [:merge
    [:map {:closed true}
     [subject-key subject-id-schema]]
    (with-now definition subject-key now-schema)]))

(defn- saved-test
  "A saved test: the id of its subject under `subject-key`, of schema `subject-id-schema`, the subject itself when
  hydrated under `subject`, of schema `subject-schema`, the inputs that stand in for the tables the subject reads, the
  expectations checked after the subject runs, and its `now` when its test type has one."
  [subject-key subject-id-schema subject subject-schema]
  (with-now [:map {:closed true}
             [:id           ms/PositiveInt]
             [:entity_id    {:optional true} :string]
             [:name         {:optional true} ::lib.schema.common/non-blank-string]
             [:description  {:optional true} [:maybe :string]]
             [:inputs       {:optional true} ::inputs]
             [:expectations {:optional true} ::expectations]
             [subject-key   {:optional true} subject-id-schema]
             [subject       {:optional true} [:maybe subject-schema]]
             [:creator_id   {:optional true} ::lib.schema.id/user]
             [:created_at   {:optional true} ms/TemporalInstant]
             [:updated_at   {:optional true} ms/TemporalInstant]]
    subject-key ::now))

(defn test-update
  "What a client sends to update a test: any of its fields, with the id of its subject under `subject-key`, of schema
  `subject-id-schema`, and its `now` of schema `now-schema`. Omitted fields are left unchanged."
  ([subject-key subject-id-schema]
   (test-update subject-key subject-id-schema ::now))
  ([subject-key subject-id-schema now-schema]
   (with-now [:map {:closed true}
              [subject-key   {:optional true} subject-id-schema]
              [:name         {:optional true} ::lib.schema.common/non-blank-string]
              [:description  {:optional true} [:maybe :string]]
              [:inputs       {:optional true} ::inputs]
              [:expectations {:optional true} ::expectations]]
     subject-key now-schema)))

(mr/def ::transform-test
  "A saved transform test."
  (saved-test :transform_id ::lib.schema.id/transform :transform :metabase.transforms.schema/transform))

(mr/def ::card-test
  "A saved card test."
  (saved-test :card_id ::lib.schema.id/card :card :metabase.queries.schema/card))

(mr/def ::action-test.parameters
  "The parameter values an action test gives its action, by the parameter's id or slug."
  [:map {:closed true}
   [:parameters {:optional true} [:maybe ::parameters]]])

(mr/def ::action-test
  "A saved action test."
  [:merge
   (saved-test :action_id ::lib.schema.id/action :action :metabase.actions.schema/action)
   ::action-test.parameters])

(mr/def ::segment-test
  "A saved segment test."
  (saved-test :segment_id ::lib.schema.id/segment :segment :metabase.segments.schema/segment))

(mr/def ::measure-test
  "A saved measure test."
  (saved-test :measure_id ::lib.schema.id/measure :measure :metabase.measures.schema/measure))

(defn- without-now
  "`snapshot`, a snapshot of a saved test, with a nil `:now` when it has none: a Revision written before its test type
  had `now` has none, and the test read the real clock when the Revision was written."
  [snapshot]
  (cond->> snapshot
    (map? snapshot) (merge {:now nil})))

(mr/def ::transform-test.revision
  "A transform test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :transform_id ::lib.schema.id/transform)])

(mr/def ::card-test.revision
  "A card test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :card_id ::lib.schema.id/card)])

(mr/def ::segment-test.revision
  "A segment test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :segment_id ::lib.schema.id/segment)])

(mr/def ::action-test.revision
  "An action test as a Revision stores it: its tracked columns."
  [:merge (test-update :action_id ::lib.schema.id/action) ::action-test.parameters])

(mr/def ::measure-test.revision
  "A measure test as a Revision stores it: its tracked columns."
  [:schema {:decode/normalize without-now} (test-update :measure_id ::lib.schema.id/measure)])

(def ^:private row-now
  "The `now` of a row a write takes, as an import reads it, before the column transform normalizes it: a moment or its
  text."
  [:fn {:error/message "must be a moment or the text of one"}
   #(or (string? %) (instance? java.time.temporal.TemporalAccessor %))])

(defn- write-create
  "What a write creates a test with: what a client sends, with its `now` as the row gives it, and the creator and
  entity id of the row."
  [subject-key subject-id-schema]
  [:merge
   (test-create subject-key subject-id-schema row-now)
   [:map {:closed true}
    [:creator_id ::lib.schema.id/user]
    [:entity_id  {:optional true} [:maybe :string]]]])

(defn- write-update
  "What a write changes in a test: its `:id` and what a client updates, with its `now` as the row gives it, and the
  creator and entity id of the row."
  [subject-key subject-id-schema]
  [:merge
   (test-update subject-key subject-id-schema row-now)
   [:map {:closed true}
    [:id         ms/PositiveInt]
    [:creator_id {:optional true} ::lib.schema.id/user]
    [:entity_id  {:optional true} [:maybe :string]]]])

(mr/def ::transform-test.update
  "What an update of a transform test takes: its `:id` and the columns to change."
  (write-update :transform_id ::lib.schema.id/transform))

(mr/def ::transform-test.create
  "What creating a transform test takes."
  (write-create :transform_id ::lib.schema.id/transform))

(mr/def ::card-test.update
  "What an update of a card test takes: its `:id` and the columns to change."
  (write-update :card_id ::lib.schema.id/card))

(mr/def ::card-test.create
  "What creating a card test takes."
  (write-create :card_id ::lib.schema.id/card))

(mr/def ::segment-test.update
  "What an update of a segment test takes: its `:id` and the columns to change."
  (write-update :segment_id ::lib.schema.id/segment))

(mr/def ::segment-test.create
  "What creating a segment test takes."
  (write-create :segment_id ::lib.schema.id/segment))

(mr/def ::action-test.update
  "What an update of an action test takes: its `:id` and the columns to change."
  [:merge (write-update :action_id ::lib.schema.id/action) ::action-test.parameters])

(mr/def ::action-test.create
  "What creating an action test takes."
  [:merge (write-create :action_id ::lib.schema.id/action) ::action-test.parameters])

(mr/def ::measure-test.update
  "What an update of a measure test takes: its `:id` and the columns to change."
  (write-update :measure_id ::lib.schema.id/measure))

(mr/def ::measure-test.create
  "What creating a measure test takes."
  (write-create :measure_id ::lib.schema.id/measure))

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
  of a test with `can_run` true can still be refused for other reasons, such as a default login that may change a
  table, or an input that lacks a column the card reads."
  [:merge
   ::card-test
   [:map {:closed true}
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::action-test.response
  "An action test as the read endpoints return it, with its newest run, `database_refusal` and `can_run`, which mean
  for an action what `::card-test.response` says they mean for a card. `database_refusal` also gives the refusal of a
  database with actions turned off, and `can_run` is also false for an action that is not a query action."
  [:merge
   ::action-test
   [:map {:closed true}
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::segment-test.response
  "A segment test as the read endpoints return it, with its newest run, `database_refusal` and `can_run`, which mean
  for a segment what `::card-test.response` says they mean for a card."
  [:merge
   ::segment-test
   [:map {:closed true}
    [:last_run         [:maybe ::data-test-run]]
    [:database_refusal [:maybe ::database-refusal]]
    [:can_run          :boolean]]])

(mr/def ::measure-test.response
  "A measure test as the read endpoints return it, with its newest run, `database_refusal` and `can_run`, which mean
  for a measure what `::card-test.response` says they mean for a card."
  [:merge
   ::measure-test
   [:map {:closed true}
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
  (into [:map {:closed true}
         [:id         ms/PositiveInt]
         [:format     {:optional true} fixture-format]
         [:created_at {:optional true} ms/TemporalInstant]
         [:updated_at {:optional true} ms/TemporalInstant]
         graph-node-creator]
        (map (fn [[k schema]] [k {:optional true} schema]))
        fixture-fields))

(mr/def ::test-suite.member.request
  "A test in a suite, as a client names it: by its type and either its id or its entity id."
  [:and
   [:map {:closed true}
    [:test_type      ::test-type]
    [:test_id        {:optional true} ms/PositiveInt]
    [:test_entity_id {:optional true} ::lib.schema.common/non-blank-string]]
   [:fn {:error/message "must have exactly one of test_id and test_entity_id"}
    (fn [member] (= 1 (count (select-keys member [:test_id :test_entity_id]))))]])

(mr/def ::test-suite.update
  "What an update of a test suite takes, without its members: its `:id` and the columns to change."
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:name        {:optional true} ::lib.schema.common/non-blank-string]
   [:description {:optional true} [:maybe :string]]])

(mr/def ::test-suite.create
  "What creating a test suite takes, without its members: the columns of an update without the `:id`, its name, creator
  and the entity id of an import."
  [:merge
   (mut/dissoc ::test-suite.update :id)
   [:map {:closed true}
    [:name       ::lib.schema.common/non-blank-string]
    [:creator_id ::lib.schema.id/user]
    [:entity_id  {:optional true} [:maybe :string]]]])

(mr/def ::test-suite-member.update
  "What an update of a member of a test suite takes: its `:id` and the columns to change."
  [:map {:closed true}
   [:id             ms/PositiveInt]
   [:suite_id       {:optional true} ms/PositiveInt]
   [:test_type      {:optional true} [:or ::test-type :keyword]]
   [:test_entity_id {:optional true} :string]
   [:position       {:optional true} :int]])

(mr/def ::test-suite-member.create
  "A member of a test suite as it is stored: the columns of an update without the `:id`, its suite, its test, by type
  and entity id, and its position."
  [:merge
   (mut/dissoc ::test-suite-member.update :id)
   [:map {:closed true}
    [:suite_id       ms/PositiveInt]
    [:test_type      ::test-type]
    [:test_entity_id :string]
    [:position       :int]]])

(mr/def ::test-suite
  "A saved test suite, without its members."
  [:map {:closed true}
   [:id          ms/PositiveInt]
   [:entity_id   :string]
   [:name        ::lib.schema.common/non-blank-string]
   [:description [:maybe :string]]
   [:creator_id  ::lib.schema.id/user]
   [:created_at  ms/TemporalInstant]
   [:updated_at  ms/TemporalInstant]])

(mr/def ::test-suite.synced-item
  "A test suite as remote sync lists it."
  [:map {:closed true}
   [:id   ms/PositiveInt]
   [:name :string]])

(mr/def ::test-suite.member
  "A test in a suite, by type and entity id. The test can be missing from this instance. `:test_type` is any keyword,
  as a suite can name a type this version does not know."
  [:map {:closed true}
   [:id             ms/PositiveInt]
   [:suite_id       ms/PositiveInt]
   [:test_type      :keyword]
   [:test_entity_id :string]
   [:position       :int]])

(mr/def ::test-suite.member.response
  "A test in a suite as the API returns it. `:status` says whether the test exists and the caller can read it; only a
  `:readable` member has its `:test_id` and `:name`."
  [:map {:closed true}
   [:test_type      :keyword]
   [:test_entity_id :string]
   [:position       :int]
   [:status         [:enum :readable :unreadable :missing]]
   [:test_id        {:optional true} ms/PositiveInt]
   [:name           {:optional true} :string]])

(mr/def ::test-suite.response
  "A test suite as the API returns it, with its members in order."
  [:merge
   ::test-suite
   [:map {:closed true}
    [:members [:sequential ::test-suite.member.response]]]])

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
  "Why a member did not pass or fail: the `:error_code` of a refusal, as the test's own run endpoint gives it, and a
  message."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:error_code {:optional true} :string]
   [:message    [:maybe :string]]])

(mr/def ::test-suite-run.stored-member
  "The outcome of one member of a suite run as the run history keeps it: no name and no result, which the reader of the
  history may not be allowed to see."
  [:map {:closed true, :decode/normalize lib.schema.common/normalize-map-no-kebab-case}
   [:test_type        [:keyword {:decode/normalize lib.schema.common/normalize-keyword}]]
   [:test_entity_id   :string]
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

(mr/def ::test-suite-run
  "A run of a test suite. `:members` is nil while the run is started, and stays nil when it ends in `:error`, or in
  `:timeout` because the process running it stopped. `:suite_id` is nil once the suite is deleted."
  [:map {:closed true}
   [:id             ms/PositiveInt]
   [:suite_id       [:maybe ms/PositiveInt]]
   [:initiated_by   [:maybe ::lib.schema.id/user]]
   [:status         ::run-status]
   [:start_time     ms/TemporalInstant]
   [:end_time       [:maybe ms/TemporalInstant]]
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

(mr/def ::test-suite-runs.response
  "A page of the runs of a suite, each with the user who started it."
  [:map {:closed true}
   [:data   [:sequential [:merge
                          ::test-suite-run
                          [:map {:closed true}
                           [:initiated_by_user [:maybe ::user]]]]]]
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
  "A saved test of schema `saved-test-schema` as serialization writes it, with references in place of ids: its subject
  under `subject-key`, the `extra-keys` of `saved-test-schema` its subject type adds, and its `now` as an ISO-8601
  string when its test type has one."
  [saved-test-schema subject-key & extra-keys]
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:select-keys saved-test-schema (into [:entity_id :name :description :inputs :expectations subject-key :creator_id]
                                          extra-keys)]
    (with-now [:map {:closed true}
               [:serdes/meta {:optional true} ::models.schema/external-meta]]
      subject-key ::now-string)]])

(mr/def ::external-transform-test
  "A TransformTest as serialization writes it, with references in place of ids."
  (external-test ::transform-test :transform_id))

(mr/def ::external-test-suite-member
  "A TestSuiteMember as serialization writes it, nested in its suite. It names its test by type and entity id, which
  serialization copies as they are: a suite can name a test the importing instance lacks."
  [:map {:closed true}
   [:test_type      [:or :keyword :string]]
   [:test_entity_id :string]
   [:position       :int]
   [:serdes/meta    {:optional true} ::models.schema/external-meta]])

(defn repeated-tests
  "The tests that more than one of `members` names, each as \"<test type> test <entity id>\". A member counts only
  when it has both a `:test_type`, a keyword or a string, and a `:test_entity_id`."
  [members]
  (into []
        (keep (fn [[[test-type eid] n]]
                (when (> n 1)
                  (str test-type " test " eid))))
        (frequencies (keep (fn [{:keys [test_type test_entity_id]}]
                             (when (and test_type test_entity_id)
                               [(name test_type) test_entity_id]))
                           members))))

(mr/def ::external-test-suite
  "A TestSuite as serialization writes it, with its members nested in order. A test can be a member at most once."
  [:schema {:registry lib.schema.id/external-registry}
   [:merge
    [:select-keys ::test-suite [:entity_id :name :creator_id]]
    [:map {:closed true}
     [:description {:optional true} [:maybe :string]]
     [:members     {:optional true} [:maybe [:and
                                             [:sequential [:ref ::external-test-suite-member]]
                                             [:fn {:error/fn (fn [{members :value} _options]
                                                               (str "names the same test more than once: "
                                                                    (str/join ", " (repeated-tests members))))}
                                              #(empty? (repeated-tests %))]]]]
     [:serdes/meta {:optional true} ::models.schema/external-meta]]]])

(mr/def ::external-card-test
  "A CardTest as serialization writes it, with references in place of ids."
  (external-test ::card-test :card_id))

(mr/def ::external-action-test
  "An ActionTest as serialization writes it, with references in place of ids."
  (external-test ::action-test :action_id :parameters))

(mr/def ::external-segment-test
  "A SegmentTest as serialization writes it, with references in place of ids."
  (external-test ::segment-test :segment_id))

(mr/def ::external-measure-test
  "A MeasureTest as serialization writes it, with references in place of ids."
  (external-test ::measure-test :measure_id))
