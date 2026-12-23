(ns metabase-enterprise.data-testing.subject
  "What a test run needs from the entity it tests, its subject: [[subject-plan]], one method per subject type."
  (:require
   [clojure.string :as str]
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase-enterprise.workspaces.core :as ws]
   [metabase.actions.schema :as actions.schema]
   [metabase.api.common :as api]
   [metabase.database-routing.core :as database-routing]
   [metabase.driver.util :as driver.u]
   [metabase.lib-be.core :as lib-be]
   [metabase.lib.core :as lib]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.id :as lib.schema.id]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.measures.schema :as measures.schema]
   [metabase.model-persistence.core :as model-persistence]
   [metabase.permissions.core :as perms]
   [metabase.queries.schema :as queries.schema]
   [metabase.query-processor.compile :as qp.compile]
   [metabase.query-processor.preprocess :as qp.preprocess]
   [metabase.segments.schema :as segments.schema]
   [metabase.transforms-base.util :as transforms-base.u]
   [metabase.transforms.schema :as transforms.schema]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]))

(set! *warn-on-reflection* true)

(mr/def ::subject-type
  "The kinds of entity a test can run."
  [:enum :transform :card :action :segment :measure])

(mr/def ::card
  "A saved Card a test can run, with its MBQL 5 query."
  [:merge
   ::queries.schema/card
   [:map {:closed true}
    [:id            ::lib.schema.id/card]
    [:name          :string]
    [:dataset_query ::lib.schema/query]]])

(mr/def ::action
  "A saved Action a test can run, as `metabase.actions.core/select-action` returns it."
  ::actions.schema/action)

(mr/def ::segment
  "A saved Segment a test can run, with its MBQL 5 definition."
  [:merge
   ::segments.schema/segment
   [:map {:closed true}
    [:name       :string]
    [:definition ::lib.schema/query]]])

(mr/def ::measure
  "A saved Measure a test can run, with its MBQL 5 definition."
  [:merge
   ::measures.schema/measure
   [:map {:closed true}
    [:name       :string]
    [:definition ::lib.schema/query]]])

(mr/def ::transform
  "A transform a test can run: a saved Transform, or the definition of one that is not saved."
  [:or ::transforms.schema/transform ::transforms.schema/transform.definition])

(mr/def ::subject
  "What a test can run, of one of the [[::subject-type]]s: a saved entity, or an unsaved transform definition."
  [:or ::transform ::card ::action ::segment ::measure])

(mr/def ::subject-plan
  "What a run needs from its subject: the database it runs on, its SQL before any temp-table rewrite, compiled with
  the test's parameter values, and whether that SQL includes SQL written by hand.

  A subject that returns rows also gives the tables whose names expectation SQL may use for its output, the token
  expectation SQL may write for the output instead (nil when there is none), and how a message names the output. A
  subject that modifies existing tables (`:writes? true`) has no output: expectations read the tables its SQL names."
  [:multi {:dispatch #(boolean (:writes? %))}
   [false [:map {:closed true}
           [:database      ::lib.schema.metadata/database]
           [:compiled      ::data-testing.compile/compiled-query]
           [:native?       :boolean]
           [:writes?       {:optional true} [:= false]]
           [:output-tables [:sequential ::data-testing.compile/output-table]]
           [:output-token  [:maybe ::data-testing.compile/output-token]]
           [:output-label  :string]]]
   [true  [:map {:closed true}
           [:database ::lib.schema.metadata/database]
           [:compiled ::data-testing.compile/compiled-query]
           [:native?  :boolean]
           [:writes?  [:= true]]]]])

(mr/def ::definition
  "The parts of a test that a run reads and a subject's plan may read: its inputs, its expectations, the moment its
  subject reads as the current time, and the values of the subject's parameters."
  [:map {:closed true}
   [:inputs       ::data-testing.schema/inputs]
   [:expectations ::data-testing.schema/expectations]
   [:now          {:optional true} [:maybe ::data-testing.schema/now]]
   [:parameters   {:optional true} [:maybe ::data-testing.schema/parameters]]])

(mr/def ::compiled-subject
  "A subject's query compiled to SQL, and whether that SQL includes SQL written by hand."
  [:map {:closed true}
   [:compiled ::data-testing.compile/compiled-query]
   [:native?  :boolean]])

(defmulti subject-plan
  "The [[::subject-plan]] of `subject`, a `subject-type`, for a test with `definition`, a [[::definition]]. Throws a typed
  refusal when `subject` cannot be tested."
  {:arglists '([subject-type subject definition])}
  (fn [subject-type _subject _definition]
    subject-type))

(defmulti check-database
  "Throws the typed refusal that every test of a `subject-type` gets on the Database with `db-id` for how the Database
  is configured, beyond the refusals of [[testable-database]]; nil when it has none. Reads only the app DB."
  {:arglists '([subject-type db-id])}
  (fn [subject-type _db-id]
    subject-type))

(defmethod check-database :default
  [_subject-type _db-id]
  nil)

(defmulti database-checked-before-compile
  "The id of the Database on which the current user's checks of a test of `subject`, a `subject-type`, run before its
  query is compiled; nil when those checks run on the compiled plan's Database instead."
  {:arglists '([subject-type subject])}
  (fn [subject-type _subject]
    subject-type))

(mu/defmethod database-checked-before-compile :default :- [:maybe ::lib.schema.id/database]
  [_subject-type _subject]
  nil)

(mu/defn ensure-no-parameters :- :nil
  "Throw `::data-testing.errors/parameters-not-taken`, naming `subject-type` and the parameters, when `definition`
  sets a parameter value."
  [subject-type         :- ::subject-type
   {:keys [parameters]} :- ::definition]
  (when (seq parameters)
    (let [names (vec (sort (keys parameters)))]
      (throw (data-testing.errors/ex
              ::data-testing.errors/parameters-not-taken
              (tru "A {0} test cannot set parameter values. This one sets: {1}."
                   (name subject-type) (str/join ", " names))
              {:parameters names})))))

(mu/defn check-not-archived :- :nil
  "Throws `::data-testing.errors/archived-subject` when `subject`, a `subject-type`, is archived."
  [subject-type :- ::subject-type
   subject      :- [:maybe [:map [:archived {:optional true} [:maybe :boolean]]]]]
  ;; Transforms have no archived state.
  (when (:archived subject)
    (throw (data-testing.errors/ex ::data-testing.errors/archived-subject
                                   (case subject-type
                                     :card    (tru "The card is archived. Restore it to test it.")
                                     :segment (tru "The segment is archived. Restore it to test it.")
                                     :action  (tru "The action is archived. Restore it to test it.")
                                     :measure (tru "The measure is archived. Restore it to test it.")
                                     (tru "The subject of this test is archived. Restore it to test it."))
                                   {}))))

(mu/defn workspace-database? :- :boolean
  "Whether the Database with `db-id` has a workspace schema, which keeps its writes away from its real tables."
  [db-id :- ::lib.schema.id/database]
  (some? (ws/db-workspace-namespace db-id)))

(mu/defn check-not-impersonated :- :nil
  "Throw `::data-testing.errors/impersonated-user` when the current user's connection to the Database with `db-id` is
  impersonated; do nothing when `db-id` is nil. Throws a 403 when `db-id` is given and no current user is bound."
  [db-id :- [:maybe ::lib.schema.id/database]]
  ;; A run executes its statements on a connection of its own, outside the query processor, which checks an
  ;; impersonated user's native SQL statement by statement.
  (when (and db-id (perms/impersonation-enforced-for-db? db-id))
    (throw (data-testing.errors/ex
            ::data-testing.errors/impersonated-user
            (tru "A user whose connection to this database is impersonated can''t create or run data tests, or change what they test.")
            {}))))

(def output-token
  "The token that expectation SQL writes for the output of a subject that has no table of its own."
  "{{output}}")

(defn compile-failure-message
  "The message of the refusal of a query under test whose compile threw `e`: that of the typed refusal that `e` wraps,
  if any, without the names of functions that the query processor puts before it."
  [e]
  (if-let [refusal (u/seek (comp :error-type ex-data) (take-while some? (iterate ex-cause e)))]
    (ex-message refusal)
    (tru "The query under test could not be compiled to SQL: {0}" (ex-message e))))

(mu/defn compile-preprocessed :- ::compiled-subject
  "`preprocessed`, a preprocessed query, compiled to SQL, and whether that SQL includes SQL written by hand: a native
  stage of the query, or of a card it reads."
  [preprocessed :- ::lib.schema/query]
  (let [{:keys [query params]} (qp.compile/compile-preprocessed preprocessed)]
    {:compiled {:query query :params params}
     :native?  (lib/any-native-stage? preprocessed)}))

(mu/defn compile-query :- ::compiled-subject
  "`query` compiled to SQL as a test runs it, and whether that SQL includes SQL written by hand. Throws
  `::data-testing.errors/uncompilable-subject` with the message `(failure-message e)`, [[compile-failure-message]] by
  default, when compiling throws `e`."
  ([query :- ::lib.schema/query]
   (compile-query query compile-failure-message))
  ([query           :- ::lib.schema/query
    failure-message :- ifn?]
   (try
     ;; The same preparation a transform's query gets: remaps would add joins to tables the test does not declare, and
     ;; the default row limit would cut the result set. A persisted model in the query stays its query: its cache
     ;; table is not a table the test can declare, and the test is of the query.
     (model-persistence/with-persisted-substituion-disabled
       (compile-preprocessed (qp.preprocess/preprocess (transforms-base.u/massage-sql-query query))))
     (catch Exception e
       (throw (data-testing.errors/ex ::data-testing.errors/uncompilable-subject (failure-message e) {} e))))))

(mu/defn query-output-plan :- ::subject-plan
  "The plan of the subject named `label` in messages, whose output is the result of its query, compiled as
  [[compile-query]] returns it, run on `database`. Expectation SQL names that result `{{output}}`."
  [database                  :- ::lib.schema.metadata/database
   {:keys [compiled native?]} :- ::compiled-subject
   label                     :- :string]
  {:database      database
   :compiled      compiled
   :native?       native?
   ;; The output is not a table in the database, so expectation SQL names it by the token, which
   ;; [[data-testing.compile/replace-tables]] turns into this reserved name.
   :output-tables [{:schema nil :name data-testing.compile/output-name}]
   :output-token  output-token
   :output-label  label})

(mu/defn testable-database :- ::lib.schema.metadata/database
  "The Database with `database-id`, if its driver can run a test. 404 when there is no such Database. Throws
  `::data-testing.errors/unsupported-driver` when its driver cannot, and `::data-testing.errors/routing-database` when
  it is a router or a destination of database routing."
  [database-id :- [:maybe ::lib.schema.id/database]]
  ;; through the metadata provider, so that a metadata-provider cache reads each Database, and its routing, once
  (let [metadata-provider (some-> database-id lib-be/application-database-metadata-provider)
        database          (api/check-404 (some-> metadata-provider lib.metadata/database-or-nil))
        driver            (keyword (:engine database))]
    (when-not (driver.u/supports? driver :transforms/testing database)
      (throw (data-testing.errors/ex
              ::data-testing.errors/unsupported-driver
              (tru "This database ({0}) does not support tests." (name driver))
              {:driver driver})))
    (when (lib.metadata/general-cached-value metadata-provider
                                             [::routing-enabled? database-id]
                                             #(database-routing/db-routing-enabled? database))
      (throw (data-testing.errors/ex
              ::data-testing.errors/routing-database
              (tru "Data tests are not available on databases that use database routing.")
              {})))
    database))

(mu/defn check-table-testable
  "Throws `::data-testing.errors/uncompilable-subject` with `empty-message`, `no-table-message` or `inactive-message`
  when the `definition` of a subject has no query to test: it reads back empty, names no table, or names a table that
  no longer exists or that sync has marked inactive (`active-table?`, a fn of a table id, says which are active)."
  [definition       :- [:maybe :map]
   active-table?    :- ifn?
   empty-message    :- :string
   no-table-message :- :string
   inactive-message :- :string]
  (letfn [(refuse [message]
            (throw (data-testing.errors/ex ::data-testing.errors/uncompilable-subject message {})))]
    (when (empty? definition)
      (refuse empty-message))
    (let [table-id (lib/primary-source-table-id definition)]
      (when-not table-id
        (refuse no-table-message))
      (when-not (active-table? table-id)
        (refuse inactive-message)))))
