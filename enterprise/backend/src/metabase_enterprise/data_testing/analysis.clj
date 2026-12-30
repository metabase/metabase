(ns metabase-enterprise.data-testing.analysis
  "The dependency analysis of a saved test: whether it could still run as written, checked as a run checks it before it
  connects, for no user."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.fixture :as data-testing.fixture]
   [metabase-enterprise.data-testing.runner :as data-testing.runner]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase-enterprise.data-testing.validator :as data-testing.validator]
   [metabase.api.common :as api]
   [metabase.app-db.core :as app-db]
   [metabase.database-routing.core :as database-routing]
   [metabase.dependencies.core :as dependencies]
   [metabase.lib.core :as lib]
   [metabase.lib.schema.validate :as lib.schema.validate]
   [metabase.premium-features.core :as premium-features]
   [metabase.util :as u]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(mu/defn analysis-version :- pos-int?
  "The version of the analysis of saved tests. Increment it when the checks of a test's validation change, so that
  the analysis job analyzes every saved test again and analyzes no other entity again.

  Version history:
  - 1: Initial version"
  []
  1)

(mu/defn analyzed? :- :boolean
  "Whether the analysis job analyzes saved tests now: while the token has the data-testing feature."
  []
  (premium-features/has-feature? :transforms-testing))

(def ^:private unflagged-refusals
  "The refusals that do not make a test broken: they are about the subject's state or its database's setup, which
  refuse a run of any test there, or about who runs the test."
  #{::data-testing.errors/archived-subject
    ::data-testing.errors/unsupported-driver
    ::data-testing.errors/actions-disabled
    ::data-testing.errors/routing-database
    ::data-testing.errors/shared-write-login
    ::data-testing.errors/impersonated-user
    ::data-testing.errors/unreadable-fixture})

(mu/defn- retry-exception :- (ms/InstanceOfClass Exception)
  "`e` as the exception that has the analysis job count a failure and analyze the test again, whose finding the failure
  does not settle."
  [e :- (ms/InstanceOfClass Exception)]
  (ex-info (or (ex-message e) (str (class e))) {:retry? true} e))

(def ^:private max-message-length
  "The length of the longest refusal message that a finding stores whole."
  254)

(mu/defn- stored-message :- :string
  "The message of the refusal `e` as a finding stores it: whole when it fits in [[max-message-length]]; else, for
  undeclared columns, naming as many as fit and the count of the rest; else cut, with an ellipsis."
  [e :- [:fn #(instance? clojure.lang.ExceptionInfo %)]]
  (let [message       (ex-message e)
        column-labels (:column-labels (ex-data e))]
    (cond
      (<= (count message) max-message-length) message
      column-labels                           (data-testing.validator/missing-input-columns-message
                                               column-labels max-message-length)
      :else                                   (str (subs message 0 (dec max-message-length)) "…"))))

(mu/defn- refusal :- [:maybe ::lib.schema.validate/error-with-source]
  "The error, naming the subject as its cause, of a test whose validation threw `e`, the test's subject being
  `subject-id`, a `subject-type`; nil when `e` does not make the test broken. A bare 404 is an error. Throws any other
  exception that is not a typed refusal, as one that has the analysis job retry the test, and rethrows a subject's
  compile failure while the app DB is unreachable."
  [subject-type :- ::lib.schema.validate/source-entity-type
   subject-id   :- ms/PositiveInt
   e            :- [:fn #(instance? clojure.lang.ExceptionInfo %)]]
  (let [{:keys [error-type status-code]} (ex-data e)
        error                            (fn [message]
                                           (assoc (lib/test-refusal-error message)
                                                  :source-entity-type subject-type
                                                  :source-entity-id   subject-id))]
    ;; a subject that fails to compile while the app DB is down says nothing about the test
    (when (and (= ::data-testing.errors/uncompilable-subject error-type)
               (not (app-db/app-db-reachable?)))
      (throw e))
    (cond
      (unflagged-refusals error-type) nil
      error-type                      (error (stored-message e))
      ;; Only a missing Database or Action is refused with a bare 404: a subject's tests are deleted with it.
      (= 404 status-code)             (error (tru "The subject of this test, or its database, no longer exists."))
      :else                           (throw (retry-exception e)))))

(mu/defn with-subjects :- [:sequential :map]
  "The saved tests `saved-tests` of the model whose saved-test spec is `test-spec`, each with what [[analysis]] reads
  in its metadata: its subject, or nil when it has none; and, shared by every test, the ids of the active tables
  among the subjects' tables and the fixtures that the tests' inputs name. Each is loaded in one read for all the
  tests."
  [{:keys [subject-key subjects]} :- :map
   saved-tests                    :- [:sequential :map]]
  (let [subjects     (subjects (into [] (comp (keep subject-key) (distinct)) saved-tests))
        id->subject  (u/index-by :id subjects)
        active-table (data-testing.db/active-table-ids (into [] (comp (keep :table_id) (distinct)) subjects))
        fixtures     (data-testing.fixture/fixtures-by-entity-id (mapv :inputs saved-tests))]
    (-> saved-tests
        (dependencies/with-row-values ::subject #(id->subject (subject-key %)))
        (dependencies/with-row-values ::active-table-ids (constantly active-table))
        (dependencies/with-row-values ::fixtures (constantly fixtures)))))

(mu/defn- hydrated-subject :- [:maybe :map]
  "The subject that [[with-subjects]] gave `saved-test`. Throws a 404 when there is none, then the typed refusal of an
  archived subject, then that of a subject that no test could run."
  [{:keys [test-type check-testable]} :- :map
   saved-test                         :- :map]
  (let [subject (api/check-404 (dependencies/row-value saved-test ::subject))]
    (data-testing.subject/check-not-archived test-type subject)
    (when check-testable
      (check-testable subject (dependencies/row-value saved-test ::active-table-ids)))
    subject))

(mu/defn analysis :- [:set ::lib.schema.validate/error-with-source]
  "The errors of `saved-test`, a saved test of the model whose saved-test spec is `test-spec`, with its subject from
  [[with-subjects]]: the refusal a run of it would give before it connects, unless that refusal is about its
  subject's state, its database or who runs it."
  [{:keys [test-type subject-key] :as test-spec} :- :map
   saved-test                                   :- :map]
  (try
    ;; with no user there is no attribute to route by, so a Router Database is analyzed as itself
    (database-routing/with-anonymous-router-access
      (let [subject (hydrated-subject test-spec saved-test)]
        (data-testing.runner/validate-test-for-no-user
         test-type
         subject
         (update (data-testing.runner/test-definition saved-test) :inputs
                 data-testing.fixture/resolve-inputs (dependencies/row-value saved-test ::fixtures)))))
    #{}
    (catch clojure.lang.ExceptionInfo e
      (if-let [error (refusal test-type (subject-key saved-test) e)]
        #{error}
        #{}))
    (catch Exception e
      (throw (retry-exception e)))))
