(ns metabase-enterprise.data-testing.errors
  "The `:error-type` vocabulary for tests, and [[ex]], the constructor every typed throw goes through.

  A refusal and a failure are different outcomes, and a caller that confuses them either gives up
  on a real bug or chases one that does not exist. Everything here is a refusal: the run did not
  happen, or could not be completed. A failing expectation is not an error — it is a result, and
  it rides back on the expectation that produced it."
  (:require
   [metabase.util.malli :as mu]
   [metabase.util.malli.schema :as ms]))

(set! *warn-on-reflection* true)

(def ^:private error-types
  "Every `:error-type` a test run can throw, and the HTTP status it carries.

  400 — the test is wrong, and its author can fix it.
  403 — the current user may not create or run this test, or change its subject, inputs, expectations or `now`, or the
        test reads something the user may not read.
  422 — the test is fine; the subject or its database prevents a run here.
  501 — the test asks for something not built yet."
  {;; 400 — authoring
   ::unknown-column             400  ; An expectation names a column the output does not have.
   ::ambiguous-column           400  ; An expectation names a column that matches several, case aside.
   ::missing-inputs             400  ; The query under test reads or modifies a table with no declared input.
   ::unused-inputs              400  ; An input is declared for a table the query under test neither reads nor modifies.
   ::duplicate-input-table      400  ; Two inputs stand in for the same table.
   ::unparseable-source         400  ; The SQL of the query under test, of an input or of an expectation could not be parsed.
   ::ambiguous-comment          400  ; The SQL of the query under test or of an expectation holds a comment form that the parser and some database read differently.
   ::modifying-statement        400  ; The SQL of the query under test of a subject that modifies no table holds a statement that changes the database.
   ::unreadable-statement       400  ; The SQL of the query under test, of an input or of an expectation holds a statement that the parser keeps as text, so the test cannot find the tables it names.
   ::ambiguous-catalog          400  ; The SQL of the query under test or of an expectation names one table under two catalogs.
   ::unremapped-reference       400  ; A real table survived the rewrite into the test's SQL.
   ::unreplaceable-reference    400  ; A table reference could not be replaced in the text of the test's SQL.
   ::no-expectations            400  ; The test checks nothing.
   ::unknown-placeholder        400  ; Expectation SQL writes a `{{...}}` that is not the output token.
   ::missing-input-columns      400  ; A rows input lacks a column the query under test reads.
   ::colliding-columns          400  ; An expectation compares one output column twice, or one the comparison names itself.
   ::missing-fixture            400  ; An input names a test fixture this instance does not have.
   ::no-output                  400  ; An expectation compares the output of a subject that writes and has none.
   ::invalid-parameters         400  ; The test's parameter values do not fit the action: a hidden or unknown parameter.
   ::parameters-not-taken       400  ; A test sets parameter values for a subject type that takes none.
   ::duplicate-name             400  ; A saved test would have the same name as another test of its subject.

   ;; 403 — the current user
   ::impersonation-statement    403  ; On a database with an impersonation policy, input or expectation SQL of a user who is not an admin is not one SELECT.
   ::impersonated-user          403  ; The user's connection to the subject's database is impersonated.
   ::unreadable-fixture         403  ; An input names a test fixture, and the user may not read test fixtures.

   ;; 422 — the subject or its environment
   ::unsupported-transform      422  ; Not a query transform (Python, say).
   ::unsupported-driver         422  ; The database does not support testing.
   ::uncompilable-subject       422  ; The subject's query does not compile to SQL.
   ::archived-subject           422  ; The subject is archived.
   ::query-failed               422  ; The query under test would not run.
   ::duplicate-output-columns   422  ; The output of the query under test has two columns of one name.
   ::setup-failed               422  ; A test input could not be materialized.
   ::expectation-failed         422  ; An expectation's own query failed to execute.
   ::unsupported-action         422  ; Not a query action (an implicit action, say).
   ::actions-disabled           422  ; The action's database does not support actions, or has them turned off.
   ::routing-database           422  ; The subject's database is a router or a destination of database routing.
   ::shared-write-login         422  ; An action's database has no writable connection, or a copy of its default one.
   ::writable-default-login     422  ; The default login of an action's database may insert, update or delete on a table.
   ::privilege-check-failed     422  ; The table privileges of the default login of an action's database could not be read.

   ;; 501 — not built yet
   ::unsupported-format         501  ; The expectation is of a type the schema knows and no `build` method handles.
   ::unsupported-test-type      501  ; An ad hoc run of a test of a type that ad hoc runs do not run.
   ::now-on-native-sql          501}); The test sets `now` on SQL written by hand; pinning the clock there is not built.

(def all
  "Every declared `:error-type`."
  (set (keys error-types)))

(mu/defn checked :- :keyword
  "Return `error-type` iff it is a member of [[all]]; otherwise throw."
  [error-type :- :keyword]
  (when-not (contains? all error-type)
    (throw (ex-info (str error-type " is not a declared test error type; see"
                         " metabase-enterprise.data-testing.errors/all.")
                    {:invalid-error-type error-type})))
  error-type)

(defmacro ex
  "Construct (not throw) a typed test ExceptionInfo. `error-type` is assoc'd into `data`
  under `:error-type` and must be a member of [[all]] — a literal keyword is checked at
  macro-expansion time, so a typo fails the build; a computed one is checked at runtime."
  ([error-type msg data]
   `(ex ~error-type ~msg ~data nil))
  ([error-type msg data cause]
   (if (keyword? error-type)
     (do (checked error-type)
         `(ex-info ~msg (assoc ~data :error-type ~error-type) ~cause))
     `(ex-info ~msg (assoc ~data :error-type (checked ~error-type)) ~cause))))

(mu/defn code :- :string
  "The public wire spelling of `error-type` under `prefix`, the endpoint family that refused: `<prefix>.<name>`. A client
  switches on it."
  [prefix     :- :string
   error-type :- :keyword]
  ;; From the keyword's name, so the two cannot drift; the keyword's namespace is a source location, not vocabulary.
  (str prefix "." (name error-type)))

(mu/defn refusal-error :- [:maybe [:map {:closed true}
                                   [:error_code :string]
                                   [:message    [:maybe :string]]]]
  "The `:error_code` and message of `e` when it is a typed refusal, under the endpoint family of `test-type`, else nil."
  [test-type :- :keyword
   e         :- (ms/InstanceOfClass Throwable)]
  (when-let [error-type (:error-type (ex-data e))]
    {:error_code (code (str (name test-type) "-test") error-type)
     :message    (ex-message e)}))

(mu/defn status-code :- :int
  "The HTTP status for `error-type`, or 500 for an untyped or unknown one."
  [error-type :- [:maybe :keyword]]
  (get error-types error-type 500))

(mu/defn refusing
  "Call `thunk`, rethrowing a typed refusal with the status of its type and its `:error-code` under `prefix`. Any other
  exception passes through unchanged."
  [prefix :- :string
   thunk  :- ifn?]
  (try
    (thunk)
    (catch clojure.lang.ExceptionInfo e
      (if-let [error-type (:error-type (ex-data e))]
        (throw (ex-info (ex-message e)
                        (assoc (dissoc (ex-data e) :error-type)
                               :status-code (status-code error-type)
                               :error-code  (code prefix error-type))))
        (throw e)))))

(mu/defn remap-message :- [:maybe :string]
  "`message` with every temp-table name in `temp->logical` replaced by the name the author wrote.

  Matching ignores case because Snowflake and H2 upper-case the generated names. A nil message
  stays nil."
  [message       :- [:maybe :string]
   temp->logical :- [:map-of :string :string]]
  (when message
    (reduce (fn [^String msg [temp logical]]
              (.replaceAll msg (str "(?i)\\b" (java.util.regex.Pattern/quote temp) "\\b")
                           (java.util.regex.Matcher/quoteReplacement logical)))
            (str message)
            temp->logical)))
