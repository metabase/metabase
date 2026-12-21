(ns metabase-enterprise.data-testing.runner
  "Orchestrates a test run over the module's separated concerns. Callers hand the runner the saved subject, and the
  saved test to run or the test definition to validate; the runner owns the connection lifecycle, hands
  ordinary arguments to each concern, and owns the HTTP decisions.

    subject      — app-db: the subject's database and its query compiled to SQL, one method per subject type
    compile      — pure: referenced tables (once), then rewrites to temp tables
    validator    — pure: may this test run? every read faked, every rewritten query on temp tables
    executor     — the one place warehouse I/O lives: create/drop temp tables, run a write, run read-backs
    expectations — check each expectation against the output temp table, or the input temp tables after a write
                   (via executor)

  Flow — compile the subject once, then thread that one result so the guard and the rewrite agree:

    subject-plan (app-db)     : the database, the subject's SQL, the names of its output; refuse a database that
                                uses database routing
      → user (app-db)           : refuse a user whose connection to the database is impersonated
      → write login (app-db)    : refuse a database with no writable connection of its own, unless it has a
                                  workspace schema
      → comments (pure)         : refuse SQL with a comment form that the database reads differently
      → referenced tables (pure): the tables the SQL reads or writes
      → statements (pure)       : refuse SQL that holds a statement the parser keeps as text
      → catalogs (pure)         : refuse SQL that names one table under two catalogs
      → name + rewrite (pure)   : a temp table per input, and the source reading them
      → validate (pure)         : reject a test that is incomplete, or whose queries would still
                                  read a real table
      → default login (warehouse): refuse a database whose default login may change a table, unless it has a
                                  workspace schema
      → run (executor)          : one connection — create the temp tables, run the subject into its
                                  output table or, when it modifies tables, run its write statement; check; drop on exit

  Before the run, the warehouse sees only the query of the default login's table privileges; a bad test is rejected
  before any temp table exists."
  (:require
   [buddy.core.codecs :as codecs]
   [buddy.core.hash :as buddy-hash]
   [clojure.string :as str]
   [java-time.api :as t]
   [malli.core :as mc]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.executor :as data-testing.executor]
   [metabase-enterprise.data-testing.expectations.empty]
   [metabase-enterprise.data-testing.expectations.equals]
   [metabase-enterprise.data-testing.expectations.protocol :as expectations.protocol]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.run-tracking :as data-testing.run-tracking]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.subject.action]
   [metabase-enterprise.data-testing.subject.card]
   [metabase-enterprise.data-testing.subject.measure]
   [metabase-enterprise.data-testing.subject.segment]
   [metabase-enterprise.data-testing.subject.transform]
   [metabase-enterprise.data-testing.test-type :as data-testing.test-type]
   [metabase-enterprise.data-testing.util :as data-testing.u]
   [metabase-enterprise.data-testing.validator :as data-testing.validator]
   [metabase.analytics.core :as analytics]
   [metabase.api.common :as api]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver :as driver]
   [metabase.driver.connection :as driver.conn]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.permissions.core :as perms]
   [metabase.premium-features.core :as premium-features]
   [metabase.query-permissions.core :as query-perms]
   [metabase.query-processor.timezone :as qp.timezone]
   [metabase.revisions.core :as revisions]
   [metabase.sql-parsing.core :as sql-parsing]
   [metabase.sql-tools.core :as sql-tools]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

;;; Required for the [[expectations.protocol/build]] methods and result schemas each type registers, and the
;;; [[data-testing.subject/subject-plan]] method of each subject type.
(comment
  metabase-enterprise.data-testing.expectations.empty/keep-me
  metabase-enterprise.data-testing.expectations.equals/keep-me
  metabase-enterprise.data-testing.subject.action/keep-me
  metabase-enterprise.data-testing.subject.card/keep-me
  metabase-enterprise.data-testing.subject.measure/keep-me
  metabase-enterprise.data-testing.subject.segment/keep-me
  metabase-enterprise.data-testing.subject.transform/keep-me)

(mr/def ::labels
  "The table the author wrote for each temp table of the run."
  [:map-of :string :string])

(mr/def ::plan
  "What [[validated-plan]] hands the run that follows it."
  [:map {:closed true}
   [:driver             :keyword]
   [:database           ::lib.schema.metadata/database]
   [:input->table       [:map-of ::data-testing.schema/input :string]]
   [:input->query       [:map-of ::data-testing.schema/input ::data-testing.compile/compiled-query]]
   [:output-table       [:maybe :string]]
   [:labels             ::labels]
   [:expectation->query [:map-of :string :string]]
   [:compiled           ::data-testing.compile/compiled-query]
   [:writes?            :boolean]])

(mr/def ::definition
  "What a run reads of a test."
  ::data-testing.subject/definition)

(def definition-keys
  "The keys of a [[::definition]]."
  (mc/explicit-keys (mr/resolve-schema ::definition)))

(defn test-definition
  "The [[::definition]] of `test-fields`, a saved test or a request body that may hold other keys."
  [test-fields]
  (select-keys test-fields definition-keys))

;;; ----------------------------------------------- What a run tested -----------------------------------------------

(defn- canonical
  "`x` with the keys of each map as strings in sorted order and the keys whose value is nil left out, so that one
  definition encodes as one JSON whether it was read from its row or from the snapshot of a Revision."
  [x]
  (cond
    (map? x)        (into (sorted-map)
                          (keep (fn [[k v]] (when (some? v) [(u/qualified-name k) (canonical v)])))
                          x)
    (sequential? x) (mapv canonical x)
    :else           x))

(mu/defn- definition-hash :- ::data-testing.schema/definition-hash
  "The SHA-256 of the JSON of `definition` in [[canonical]] form, in lower-case hex."
  [definition :- :map]
  (-> definition canonical json/encode buddy-hash/sha256 codecs/bytes->hex))

(defn- subject-definition
  "What a run of a `subject-type` test reads of `subject`: the keys that the type's spec lists, without the `lib/uuid`
  values of its queries, which a query stored in legacy MBQL gets anew on each read."
  [subject-type subject]
  (revisions/comparable-definition
   (select-keys subject (:subject-definition-keys (data-testing.test-type/spec subject-type)))))

(defn- own-test-definition
  "What a run of `saved-test`, a `subject-type` test, reads of the test itself: its [[::definition]] and the id of its
  subject."
  [subject-type saved-test]
  (assoc (test-definition saved-test)
         :subject-id (get saved-test (:subject-key (data-testing.test-type/spec subject-type)))))

(mu/defn definition-hashes :- [:map {:closed true}
                               [:subject_definition_hash ::data-testing.schema/definition-hash]
                               [:test_definition_hash    ::data-testing.schema/definition-hash]]
  "The hashes of what a run of `saved-test`, a `subject-type` test, reads of `subject`, and of the test and `fixtures`,
  the fixtures by entity id that its inputs name. Two runs that read the same have the same hashes."
  [subject-type :- ::data-testing.subject/subject-type
   subject      :- [:maybe :map]
   saved-test   :- ::data-testing.schema/saved-test
   fixtures     :- [:map-of :string :map]]
  {:subject_definition_hash (definition-hash (subject-definition subject-type subject))
   :test_definition_hash    (definition-hash {:test     (own-test-definition subject-type saved-test)
                                              :fixtures (update-vals fixtures #(select-keys % [:columns :rows]))})})

(defn- verified-revision-id
  "The id of the latest Revision of the `model` row with `id` when `definition-of` its snapshot hashes to `expected`,
  the hash of what the run reads; nil otherwise, as when a write that records no Revision came after it."
  [model id definition-of expected]
  (when-let [{revision-id :id snapshot :object} (revisions/latest-revision (name model) id)]
    (when (= expected (definition-hash (definition-of snapshot)))
      revision-id)))

(mu/defn- tested :- ::data-testing.schema/tested-definition
  "What a run of `saved-test` against `subject`, of `subject-type`, tests, as the run starts. `fixtures` are the
  fixtures by entity id that the run loads for the inputs."
  [subject-type :- ::data-testing.subject/subject-type
   subject      :- ::data-testing.subject/subject
   saved-test   :- ::data-testing.schema/saved-test
   fixtures     :- [:map-of :string :map]]
  (let [{test-model :model :keys [subject-model]} (data-testing.test-type/spec subject-type)
        hashes                                    (definition-hashes subject-type subject saved-test fixtures)]
    (assoc hashes
           :subject_id          (:id subject)
           :subject_revision_id (verified-revision-id subject-model (:id subject)
                                                      #(subject-definition subject-type %)
                                                      (:subject_definition_hash hashes))
           :test_revision_id    (verified-revision-id
                                 test-model (:id saved-test)
                                 #(own-test-definition subject-type %)
                                 (definition-hash (own-test-definition subject-type saved-test))))))

(defn- tested-or-nil
  "[[tested]], with the fixtures that the delay `fixtures` holds, or nil when computing it fails, logged, so that the
  run is recorded without it."
  [subject-type subject {test-id :id :as saved-test} fixtures]
  (data-testing.run-tracking/call-or-log-failure
   (str "compute what a run of test " test-id " tested")
   #(tested subject-type subject saved-test @fixtures)))

(mr/def ::built-expectation
  "An expectation built by [[expectations.protocol/build]]."
  [:fn #(satisfies? expectations.protocol/Expectation %)])

(mr/def ::context
  "What an expectation is given to build its queries and read their answers: the driver; the output temp table and
  the columns it has, or a nil table and no columns when the subject modifies tables; the SQL the run executes for an
  expectation written in SQL; and the expectation's own temp tables and their columns once they exist."
  [:map {:closed true}
   [:driver             :keyword]
   [:output-table       [:maybe :string]]
   [:expectation-query  {:optional true} :string]
   [:output-columns     {:optional true} [:sequential ::data-testing.schema/result-column]]
   [:temp-tables        {:optional true} [:map-of :string :string]]
   [:temp-table-columns {:optional true} [:map-of :string [:sequential ::data-testing.schema/result-column]]]])

(mr/def ::probe
  "A query an expectation needs run."
  [:map {:closed true}
   [:query    :string]
   [:params   [:maybe [:sequential ::lib.schema.common/field-value]]]
   [:max-rows :int]])

(mr/def ::probes
  "The queries an expectation needs, by probe id: the ids the expectation types use."
  [:map {:closed true}
   [:violations     {:optional true} ::probe]
   [:comparison     {:optional true} ::probe]
   [:actual-count   {:optional true} ::probe]
   [:expected-count {:optional true} ::probe]])

(mr/def ::probe-results
  "What each probe of [[::probes]] read: its rows and the columns describing them."
  (let [result [:map {:closed true}
                [:rows    [:sequential [:sequential ms/FieldValue]]]
                [:columns [:sequential ::data-testing.schema/result-column]]]]
    [:map {:closed true}
     [:violations     {:optional true} result]
     [:comparison     {:optional true} result]
     [:actual-count   {:optional true} result]
     [:expected-count {:optional true} result]]))

(mu/defn- table-labels :- ::labels
  "The map from each temp table of the run to the name the author wrote, for rewriting warehouse error messages that
  can only speak in generated names. `output-table` and `output-label` are nil when the subject has no output."
  [output-label :- [:maybe :string]
   input->table :- [:map-of ::data-testing.schema/input :string]
   output-table :- [:maybe :string]]
  (into (if output-table {output-table output-label} {})
        (map (fn [[input table]] [table (data-testing.validator/table-label (:table input))]))
        input->table))

(mu/defn- warehouse-said :- [:maybe :string]
  "What the warehouse told us about `e`, with every generated temp-table name replaced by the one
  the author wrote, or nil when it said nothing."
  [e      :- (ms/InstanceOfClass Throwable)
   labels :- ::labels]
  (data-testing.errors/remap-message (ex-message e) labels))

(mu/defn- rethrow-remapped :- :nil
  "Rethrow `e` as `error-type` behind `message`, quoting the warehouse where it had something to say."
  [e          :- (ms/InstanceOfClass Throwable)
   error-type :- :keyword
   message    :- :string
   labels     :- ::labels]
  (let [cause (warehouse-said e labels)]
    (throw (data-testing.errors/ex
            error-type
            (if cause (str message " " cause) message)
            {:cause cause}
            e))))

(mu/defn- run-probes! :- ::probe-results
  "Run one expectation's probes on `conn`, returning `{probe-id rows}`."
  [driver :- :keyword
   conn   :- ::data-testing.schema/connection
   probes :- ::probes]
  (update-vals probes
               (fn [{:keys [query params max-rows]}]
                 (data-testing.executor/run-query driver conn [query (vec params)] max-rows))))

(mu/defn- check-expectation :- ::data-testing.schema/expectation-result
  "The result map for one expectation. An expectation whose own query fails is reported as an error
  on that expectation rather than failing the whole run. The temp tables it needs are created
  before its probes and dropped after them."
  [driver      :- :keyword
   conn        :- ::data-testing.schema/connection
   context     :- ::context
   expectation :- ::built-expectation
   labels      :- ::labels]
  (let [temp-tables (atom {})]
    (try
      (doseq [[id query] (expectations.protocol/temp-tables expectation context)]
        (let [table (driver/temp-table-name driver)]
          (swap! temp-tables assoc id table)
          (data-testing.executor/create-temp-table! driver conn table query)))
      (let [context (assoc context
                           :temp-tables        @temp-tables
                           :temp-table-columns (update-vals @temp-tables
                                                            #(data-testing.executor/table-columns driver conn %)))]
        (->> (expectations.protocol/probes expectation context)
             (run-probes! driver conn)
             (expectations.protocol/interpret expectation context)))
      (catch Exception e
        {:name   (:name expectation)
         :type   (:type expectation)
         :status :error
         :error  {:type    (or (:error-type (ex-data e))
                               ::data-testing.errors/expectation-failed)
                  :message (or (warehouse-said e labels)
                               (tru "The expectation could not be run, and the database gave no reason."))}})
      (finally
        (doseq [table (vals @temp-tables)]
          (data-testing.executor/drop-temp-table! driver conn table))))))

(mu/defn- columns-read :- [:maybe [:set ::data-testing.validator/column-read]]
  "The columns of tables that `sql` reads, as `metadata-provider` spells them, or nil when the parser reports an error
  in `sql`. A column is left out when `metadata-provider` does not list it, when only a wildcard reads it, or when its
  reference could also read something else: a column of another table, a column whose name differs only in case, a
  computed value, or a column of a source whose columns are unknown."
  [driver            :- :keyword
   metadata-provider :- ::lib.schema.metadata/metadata-provider
   sql               :- :string]
  (let [{:keys [used-fields returned-fields errors]} (sql-tools/field-references driver sql)]
    (when (empty? errors)
      (into #{}
            (comp (filter #(= :single-column (:type %)))
                  (keep (fn [field]
                          (let [[column & more] (sql-tools/field-candidates driver metadata-provider field)]
                            (when (and (:table-id column) (not more))
                              (let [{:keys [schema name]} (lib.metadata/table metadata-provider (:table-id column))]
                                {:schema schema :name name :column (:name column)}))))))
            (concat used-fields returned-fields)))))

(mu/defn- source-tables :- [:set ::data-testing.schema/table]
  "The tables the subject's `sql` reads or writes, or a refusal naming what would not parse."
  [driver :- :keyword
   sql    :- :string]
  (try
    (data-testing.compile/referenced-tables driver sql)
    (catch Exception e
      (if (sql-parsing/parse-error? e)
        (throw (data-testing.errors/ex
                ::data-testing.errors/unparseable-source
                (tru "The SQL of the query under test could not be parsed for test input validation: {0}"
                     (sql-parsing/parse-error-message e))
                {}))
        (throw e)))))

(mu/defn- create-inputs! :- :nil
  "Materialize each input of `input->table` as its temp table on `conn`, filled by its query in `input->query`."
  [driver       :- :keyword
   conn         :- ::data-testing.schema/connection
   input->table :- [:map-of ::data-testing.schema/input :string]
   input->query :- [:map-of ::data-testing.schema/input ::data-testing.compile/compiled-query]
   labels       :- ::labels]
  (doseq [[input table] input->table]
    (try
      (data-testing.executor/create-temp-table! driver conn table (input->query input))
      (catch Exception e
        (rethrow-remapped e ::data-testing.errors/setup-failed
                          (tru "Could not create the test input for {0}:"
                               (data-testing.validator/table-label (:table input)))
                          labels)))))

(mu/defn- check-output-columns! :- :nil
  "Refuse the output `columns` of the query under test unless their names are distinct, as `driver` compares column
  names."
  [driver  :- :keyword
   columns :- [:sequential ::data-testing.schema/result-column]]
  (let [same-name (partial data-testing.u/column-key (data-testing.u/column-names-ignore-case? driver))]
    (when-let [repeated (seq (for [[_name [column-name & more]] (group-by same-name (map :name columns))
                                   :when (seq more)]
                               column-name))]
      (throw (data-testing.errors/ex
              ::data-testing.errors/duplicate-output-columns
              (tru "The output of the query under test has more than one column named: {0}. A run stores the output in a table, which cannot hold two columns of one name."
                   (str/join ", " repeated))
              {:columns       (vec repeated)
               :response/keys #{:columns}})))))

(mu/defn- run-subject! :- :any
  "Call `thunk`, which runs the query under test, and return what `thunk` returns. Rethrows a failure of `thunk` as
  `::data-testing.errors/query-failed`, quoting the warehouse with each temp table of `labels` named as the author
  wrote it."
  [labels :- ::labels
   thunk  :- ifn?]
  ;; The query names only the inputs' temp tables, as the parser read it.
  (try
    (thunk)
    (catch Exception e
      (rethrow-remapped e ::data-testing.errors/query-failed (tru "The query under test failed to run:") labels))))

(mu/defn- create-output! :- :nil
  "Run the query under test on `conn`, materializing its output as the temp table `output-table`. Throws
  `::data-testing.errors/duplicate-output-columns` when two columns of the output share a name, as `driver` compares
  column names."
  [driver       :- :keyword
   conn         :- ::data-testing.schema/connection
   output-table :- :string
   compiled     :- ::data-testing.compile/compiled-query
   labels       :- ::labels]
  (check-output-columns!
   driver
   (:columns (run-subject! labels #(data-testing.executor/run-query driver conn
                                                                    [(:query compiled) (vec (:params compiled))] 1))))
  (run-subject! labels #(data-testing.executor/create-temp-table! driver conn output-table compiled))
  nil)

(mu/defn- check-expectations :- [:sequential ::data-testing.schema/expectation-result]
  "The result of every expectation, passing ones included, against the output temp table, or against the input temp
  tables when the subject modifies tables. `expectation->query` is the SQL the run executes for each expectation
  written in SQL, by name."
  [driver             :- :keyword
   conn               :- ::data-testing.schema/connection
   context            :- ::context
   expectations       :- ::data-testing.schema/expectations
   expectation->query :- [:map-of :string :string]
   labels             :- ::labels]
  (let [context (cond-> context
                  (:output-table context)
                  (assoc :output-columns
                         (data-testing.executor/table-columns driver conn (:output-table context))))]
    (mapv (fn [{:keys [name] :as expectation}]
            (check-expectation driver conn
                               (if-let [query (expectation->query name)]
                                 (assoc context :expectation-query query)
                                 context)
                               (expectations.protocol/build expectation) labels))
          expectations)))

(mu/defn runnable-database-ids :- [:set ::lib.schema.id/database]
  "Those of `db-ids` where the current user has the permission to run native SQL, their connection is not
  impersonated, and Database Routing gives them a connection. A run sends a test's SQL outside the query processor,
  which is what refuses an impersonated user's SQL that could leave the impersonation role."
  [db-ids :- [:sequential ::lib.schema.id/database]]
  (let [native    (query-perms/native-query-database-ids db-ids)
        ;; `impersonated-user?` reads the user's policies once, so a user with none costs no statement per Database.
        permitted (cond->> native
                    (and (seq native) (perms/impersonated-user?))
                    (into #{} (remove perms/impersonation-enforced-for-db?)))]
    (if (seq permitted)
      (reduce disj permitted (database-routing/unroutable-database-ids (vec permitted)))
      permitted)))

(mu/defn- check-runnable :- :nil
  "Throw as [[data-testing.subject/check-not-impersonated]] does, and a 403 unless [[runnable-database-ids]] holds
  `db-id`."
  [db-id :- [:maybe ::lib.schema.id/database]]
  (data-testing.subject/check-not-impersonated db-id)
  (api/check-403 (and db-id (contains? (runnable-database-ids [db-id]) db-id)))
  nil)

(mu/defn- subject-plan :- ::data-testing.subject/subject-plan
  "The [[data-testing.subject/subject-plan]] of `subject` for a test with `definition`, compiled with its `now` standing
  for the current time when it is given. Throws `::data-testing.errors/now-on-native-sql` when `now` is given and the
  subject's SQL includes SQL written by hand."
  [subject-type                 :- ::data-testing.subject/subject-type
   subject                      :- ::data-testing.subject/subject
   {:keys [now] :as definition} :- ::definition]
  (if-not now
    (data-testing.subject/subject-plan subject-type subject definition)
    (let [plan (qp.timezone/with-pinned-now (t/instant now)
                 (data-testing.subject/subject-plan subject-type subject definition))]
      (when (:native? plan)
        (throw (data-testing.errors/ex
                ::data-testing.errors/now-on-native-sql
                (tru "This test cannot set `now`: its query is written in SQL, or built on a question written in SQL, and `now` does not change the current time inside SQL. Remove `now`, or test a query built without SQL.")
                {})))
      plan)))

(mu/defn- check-own-write-connection
  "Throw `::data-testing.errors/shared-write-login` unless `database` has a writable connection that sets some detail
  to a value other than its default connection's."
  [database :- ::lib.schema.metadata/database]
  (let [write-details (driver.conn/details-for-exact-type database :write-data)
        details       (driver.conn/details-for-exact-type database :default)]
    (cond
      (and (empty? write-details) (not (premium-features/enable-writable-connection?)))
      (throw (data-testing.errors/ex
              ::data-testing.errors/shared-write-login
              (tru "Data tests require a writable connection, which your plan does not include.")
              {}))

      (empty? write-details)
      (throw (data-testing.errors/ex
              ::data-testing.errors/shared-write-login
              (tru "Data tests on this database require a writable connection.")
              {}))

      ;; A writable connection's details are merged over the default connection's. Every stored writable connection
      ;; holds the marker `:write-data-connection`, which no default connection holds.
      (= details (merge details (dissoc write-details :write-data-connection)))
      (throw (data-testing.errors/ex
              ::data-testing.errors/shared-write-login
              (tru "Data tests on this database require a writable connection that differs from its default connection.")
              {})))))

(def ^:private writable-tables-named
  "The most tables, of those the default login may change, that a refusal names."
  3)

(def ^:private privilege-query-timeout-seconds
  "The longest that the query of the default login's table privileges may run."
  30)

(mu/defn- writable-tables :- [:sequential :string]
  "Each table or view that `database`'s default login may insert, update or delete on, with those privileges, as far
  as `driver` can list them. Throws `::data-testing.errors/privilege-check-failed` when the list cannot be read."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database]
  (let [privileges (try
                     ;; Realized here, so that a row that fails to read is caught as well as a failed query.
                     (vec (driver/current-user-table-privileges driver database
                                                                :timeout-seconds privilege-query-timeout-seconds))
                     (catch InterruptedException e
                       (throw e))
                     (catch Exception e
                       (throw (data-testing.errors/ex
                               ::data-testing.errors/privilege-check-failed
                               (if (driver/query-canceled? driver e)
                                 (tru "Could not read the table privileges of this database''s default connection: the query took longer than {0} seconds."
                                      privilege-query-timeout-seconds)
                                 (tru "Could not read the table privileges of this database''s default connection: {0}"
                                      (ex-message e)))
                               {:database-id (:id database)}
                               e))))]
    (for [{:keys [schema table insert delete] update-privilege :update} privileges
          :let  [granted (cond-> []
                           insert           (conj "insert")
                           update-privilege (conj "update")
                           delete           (conj "delete"))]
          :when (seq granted)]
      (str (if schema (str schema "." table) table) " (" (str/join ", " granted) ")"))))

(mu/defn- check-read-only-default-login*
  "Throw `::data-testing.errors/writable-default-login` when `database`'s default login may insert, update or delete
  on a table or view, as far as `driver` can list the login's table privileges; pass when `driver` lacks the
  `:table-privileges` feature. Throws `::data-testing.errors/privilege-check-failed` when the list cannot be read.

  The check sees some table privileges only: it does not see a superuser's other powers, a role the login may switch to,
  or a function that runs as its owner."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database]
  (when (driver.u/supports? driver :table-privileges database)
    (when-let [writable (seq (writable-tables driver database))]
      (let [named (str/join "; " (take writable-tables-named (sort writable)))]
        (throw (data-testing.errors/ex
                ::data-testing.errors/writable-default-login
                (if (= 1 (count writable))
                  (tru "Data tests on this database require a read-only default connection, apart from temporary tables. Its login may change {0}."
                       named)
                  (tru "Data tests on this database require a read-only default connection, apart from temporary tables. Its login may change {0} tables or views, such as {1}."
                       (count writable)
                       named))
                {}))))))

(mu/defn- check-read-only-default-login
  "As [[check-read-only-default-login*]]. `verdicts` is nil, or an atom of a map from a Database's id to the check's
  result there: nil, or the refusal that it threw. With an atom, the check reads a Database's privileges once, keeps
  the result, and later returns or rethrows it."
  [driver   :- :keyword
   database :- ::lib.schema.metadata/database
   verdicts :- [:maybe (ms/InstanceOfClass clojure.lang.Atom)]]
  (if verdicts
    (let [verdict (if (contains? @verdicts (:id database))
                    (get @verdicts (:id database))
                    (let [verdict (try
                                    (check-read-only-default-login* driver database)
                                    (catch clojure.lang.ExceptionInfo e
                                      (if (:error-type (ex-data e)) e (throw e))))]
                      (swap! verdicts assoc (:id database) verdict)
                      verdict))]
      (when verdict
        (throw verdict)))
    (check-read-only-default-login* driver database)))

(mu/defn- check-database-connections :- :boolean
  "Throw the refusal of `database`'s connections unless it has a workspace schema; return whether it has one."
  [database :- ::lib.schema.metadata/database]
  (let [workspace? (data-testing.subject/workspace-database? (:id database))]
    (when-not workspace?
      (check-own-write-connection database))
    workspace?))

(mr/def ::checks
  "The checks of the current user that [[validated-plan]] makes: `:check-user`, called with the id of a Database or
  nil, and `:check-fixtures`, called with the test's inputs. Each throws when the current user may not go on."
  [:map {:closed true}
   [:check-user     ifn?]
   [:check-fixtures ifn?]])

(def ^:private no-user-checks
  "The [[::checks]] of a validation that no user asked for: none."
  {:check-user     (constantly nil)
   :check-fixtures (constantly nil)})

(mu/defn- validated-plan :- ::plan
  "Everything a run needs, resolved and checked but not yet executed: the database and driver the subject runs
  against, a temp table per input and one for its output unless it modifies tables, the subject's query rewritten to
  read them, and the labels a message renders them as. `check-fixtures` runs on the inputs before their fixtures are
  read. `check-user` runs on the Database that [[data-testing.subject/database-checked-before-compile]] names, before
  the subject's query is compiled, and on the compiled plan's Database, unless that is the same one, before its SQL
  is parsed or checked. With `check-setup?`, the plan also checks how the Database is set up to run tests:
  [[data-testing.subject/check-database]] and the Database's connections after the subject's query is compiled, and,
  last, unless the Database has a workspace schema, the default login's table privileges, the one check that queries
  the warehouse, keeping its results in `privilege-verdicts`, nil or an atom.

  Throws a typed refusal of [[metabase-enterprise.data-testing.errors]] for every reason a run would refuse the test,
  so a caller that only wants the answer to \"could this run?\" gets it by asking for the plan and discarding it.
  The checks of a current user throw a 403 when none is bound.

  An input that names a fixture is read as the fixture's rows written in the test, so every check on rows applies to
  it, and the subject's plan reads it as those rows. The rows are those of `fixtures`, a delay of the fixtures by entity
  id, when it is given, which is realized only after `check-fixtures`; otherwise they are read here."
  [subject-type                          :- ::data-testing.subject/subject-type
   subject                               :- ::data-testing.subject/subject
   {:keys [expectations] :as definition} :- ::definition
   {:keys [check-user check-fixtures]}   :- ::checks
   {:keys [check-setup? privilege-verdicts fixtures]} :- [:map {:closed true}
                                                          [:check-setup? :boolean]
                                                          [:privilege-verdicts {:optional true}
                                                           [:maybe (ms/InstanceOfClass clojure.lang.Atom)]]
                                                          [:fixtures {:optional true}
                                                           (ms/InstanceOfClass clojure.lang.Delay)]]]
  (data-testing.subject/check-not-archived subject-type subject)
  (check-fixtures (:inputs definition))
  (let [inputs         (data-testing.fixture/resolve-inputs (:inputs definition) (some-> fixtures deref))
        checked-db-id  (data-testing.subject/database-checked-before-compile subject-type subject)
        _              (some-> checked-db-id check-user)
        {:keys [database compiled writes? output-tables output-token output-label]}
        (subject-plan subject-type subject (assoc definition :inputs inputs))
        _              (when-not (= checked-db-id (:id database))
                         (check-user (:id database)))
        writes?        (boolean writes?)
        driver         (keyword (:engine database))
        workspace?     (when check-setup?
                         (data-testing.subject/check-database subject-type (:id database))
                         (check-database-connections database))
        _              (data-testing.validator/check-comments driver nil (:query compiled))
        source-tables  (source-tables driver (:query compiled))
        _              (data-testing.validator/check-statements driver nil (:query compiled))
        input->table   (into {} (map (fn [input] [input (driver/temp-table-name driver)])) inputs)
        output-table   (when-not writes? (driver/temp-table-name driver))
        default-schema (:default-schema database)
        _              (data-testing.validator/check-catalogs driver nil (:query compiled) default-schema)
        replacements   (data-testing.compile/table-replacements (or output-tables []) input->table output-table
                                                                default-schema)
        rewritten      (data-testing.compile/rewrite-query driver compiled replacements)
        input->query   (into {} (map (fn [input] [input (data-testing.compile/compile-input driver input)])) inputs)
        expectation->query
        (data-testing.validator/validate
         driver
         {:inputs              inputs
          :expectations        expectations
          :referenced-tables   source-tables
          :rewritten-query (:query rewritten)
          :replacements        replacements
          :output-token        output-token
          :default-schema      default-schema
          :writes?             writes?
          :columns-read        (columns-read driver (lib-be/application-database-metadata-provider (:id database))
                                             (:query compiled))
          :ignore-case?        (data-testing.u/column-names-ignore-case? driver)})]
    ;; Last, since it is the one check that queries the warehouse.
    (when (and check-setup? (not workspace?))
      (check-read-only-default-login driver database privilege-verdicts))
    {:driver             driver
     :database           database
     :input->table       input->table
     :input->query       input->query
     :output-table       output-table
     :labels             (table-labels output-label input->table output-table)
     :expectation->query expectation->query
     :compiled           rewritten
     :writes?            writes?}))

(mu/defn validate-test :- :nil
  "Refuse a test of `subject`, a `subject-type`, with `definition` unless it could run: the same checks a run makes
  before it creates any temp table, including the query of the default login's table privileges.

  Returns nil when there is nothing to refuse, and otherwise throws the refusal the run would have thrown, so a test
  is turned away as it is authored rather than only when somebody runs it."
  [subject-type :- ::data-testing.subject/subject-type
   subject      :- ::data-testing.subject/subject
   definition   :- ::definition]
  (validated-plan subject-type subject definition
                  {:check-user     data-testing.subject/check-not-impersonated
                   :check-fixtures data-testing.fixture/check-readable}
                  {:check-setup? true})
  nil)

(mu/defn validate-test-for-no-user :- :nil
  "Refuse a test of `subject`, a `subject-type`, with `definition` unless it could run, as [[validate-test]] does, but
  without the checks of the current user (whether the user may read the fixtures it names, whether the user's
  connection to the database is impersonated, and the user's sandboxes, which `validate-test` applies when it compiles
  the subject) and without the checks of how the Database is set up to run tests, so that a refusal for the setup
  hides no other refusal."
  [subject-type :- ::data-testing.subject/subject-type
   subject      :- ::data-testing.subject/subject
   definition   :- ::definition]
  (validated-plan subject-type subject definition no-user-checks {:check-setup? false})
  nil)

(mu/defn- run-refusal :- [:maybe ::data-testing.schema/run-refusal]
  "The message and error code the run endpoint of `subject-type` gives for `e` when it is a typed refusal, else nil."
  [subject-type :- ::data-testing.subject/subject-type
   e            :- (ms/InstanceOfClass Throwable)]
  (when-let [error-type (:error-type (ex-data e))]
    {:message    (ex-message e)
     :error-code (data-testing.errors/code (str (name subject-type) "-test") error-type)}))

(mu/defn- check-database :- :nil
  "Throw the refusal that every run of a test of `subject-type` on the Database with `db-id` gets from the app-DB
  checks of the Database: a driver that runs tests, no database routing, [[data-testing.subject/check-database]] of
  `subject-type`, and a writable connection of its own or a workspace schema. 404 when there is no such Database. The
  default login's table privileges are not read."
  [subject-type :- ::data-testing.subject/subject-type
   db-id        :- ::lib.schema.id/database]
  (let [database (data-testing.subject/testable-database db-id)]
    (data-testing.subject/check-database subject-type db-id)
    (check-database-connections database)
    nil))

(mu/defn database-refusal :- [:maybe ::data-testing.schema/database-refusal]
  "The refusal that [[check-database]] throws for `subject-type` and `db-id`, as a message and an `:error_code`, or nil."
  [subject-type :- ::data-testing.subject/subject-type
   db-id        :- ::lib.schema.id/database]
  (try
    (check-database subject-type db-id)
    (catch clojure.lang.ExceptionInfo e
      (if-let [{:keys [message error-code]} (run-refusal subject-type e)]
        {:message message :error_code error-code :database_id db-id}
        (throw e)))))

(mu/defn run-test! :- ::data-testing.schema/run-result
  "Run `saved-test` against `subject`, a `subject-type`, and return each expectation's result. Records the run and
  sends the `data_test_run_completed` Snowplow event. Options: `:on-start`, called with the run's id once the run is
  recorded; `:suite-member?`, true for a member of a suite run; `:privilege-verdicts`, an atom shared by the runs of
  one suite run, so that each Database's table privileges are read once.

  Throws a 403, with nothing recorded or sent, unless [[runnable-database-ids]] holds the database the subject runs
  against; throws a typed refusal from [[metabase-enterprise.data-testing.errors]] when the run cannot happen. A failing
  expectation is not a refusal: it rides back as that expectation's own result."
  ([subject-type :- ::data-testing.subject/subject-type
    subject      :- ::data-testing.subject/subject
    saved-test   :- ::data-testing.schema/saved-test]
   (run-test! subject-type subject saved-test {}))
  ([subject-type                                             :- ::data-testing.subject/subject-type
    subject                                                  :- ::data-testing.subject/subject
    {test-id :id :keys [expectations] :as saved-test}         :- ::data-testing.schema/saved-test
    {:keys [on-start suite-member? privilege-verdicts]}      :- [:map {:closed true}
                                                                 [:on-start {:optional true} ifn?]
                                                                 [:suite-member? {:optional true} :boolean]
                                                                 [:privilege-verdicts {:optional true}
                                                                  (ms/InstanceOfClass clojure.lang.Atom)]]]
   (let [;; read once, for the rows the run loads and for the hash of what it tested
         fixtures     (delay (data-testing.fixture/fixtures-by-entity-id [(:inputs saved-test)]))
         {:keys [driver database input->table input->query output-table labels expectation->query compiled writes?]}
         (try
           (validated-plan subject-type subject (test-definition saved-test)
                           {:check-user     check-runnable
                            :check-fixtures data-testing.fixture/check-readable}
                           {:check-setup?       true
                            :privilege-verdicts privilege-verdicts
                            :fixtures           fixtures})
           (catch clojure.lang.ExceptionInfo e
             ;; A privilege query that failed is recorded as a run with the status `error`, like a run whose query
             ;; fails.
             (when (= ::data-testing.errors/privilege-check-failed (:error-type (ex-data e)))
               (let [{run-id :id} (data-testing.run-tracking/start-run! subject-type test-id api/*current-user-id*
                                                                        (:database-id (ex-data e))
                                                                        (tested-or-nil subject-type subject saved-test
                                                                                       fixtures))]
                 (try
                   (when on-start
                     (on-start run-id))
                   (finally
                     (data-testing.run-tracking/finish-run! run-id :error (run-refusal subject-type e))))))
             (throw e)))
         {run-id :id} (data-testing.run-tracking/start-run! subject-type test-id api/*current-user-id* (:id database)
                                                            (tested-or-nil subject-type subject saved-test fixtures))
         timer        (u/start-timer)
         final-status (atom :error)
         stored       (atom nil)]
     (try
       (when on-start
         (on-start run-id))
       (let [result
             (driver/do-with-test-connection
              driver database
              (fn [conn]
                (try
                  (create-inputs! driver conn input->table input->query labels)
                  (if writes?
                    (run-subject! labels #(data-testing.executor/execute! driver conn compiled))
                    (create-output! driver conn output-table compiled labels))
                  (let [results (check-expectations driver conn
                                                    {:driver       driver
                                                     :output-table output-table}
                                                    expectations expectation->query labels)]
                    {:status       (if (every? #(= :passed (:status %)) results) :passed :failed)
                     :expectations results
                     :tables       labels})
                  (finally
                    (doseq [table (cond->> (vals input->table) output-table (cons output-table))]
                      (data-testing.executor/drop-temp-table! driver conn table))))))]
         (reset! final-status (:status result))
         (reset! stored result)
         result)
       (catch Throwable e
         (reset! stored (run-refusal subject-type e))
         (throw e))
       (finally
         (let [finished (data-testing.run-tracking/finish-run! run-id @final-status @stored)]
           ;; telemetry must not change the run's outcome: `track-event!` can throw before its own `try`
           (try
             (analytics/track-event! :snowplow/simple_event
                                     {:event          "data_test_run_completed"
                                      :target_id      test-id
                                      :event_detail   (name subject-type)
                                      ;; 0 rows finished: the reaper had already timed the run out
                                      :result         (if (pos? finished) (name @final-status) "timeout")
                                      :duration_ms    (long (u/since-ms timer))
                                      :triggered_from (if suite-member? "suite" "direct")})
             (catch Exception e
               (log/warn e "Failed to send the data_test_run_completed Snowplow event")))))))))
