(ns metabase-enterprise.data-testing.subject.measure
  "The `:measure` subject: the value of a measure over its table, as a table of one row with one column, `result`.
  Expectation SQL names that table `{{output}}`."
  (:require
   [metabase-enterprise.data-testing.db :as data-testing.db]
   [metabase-enterprise.data-testing.errors :as data-testing.errors]
   [metabase-enterprise.data-testing.subject :as data-testing.subject]
   [metabase.driver.sql.normalize :as sql.normalize]
   [metabase.lib.core :as lib]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.malli :as mu]))

(mu/defn- output-column :- :string
  "The name of the one column of a measure test's output on `driver`, whatever the measure computes: `result`, in the
  letter case that `driver` gives an unquoted `result` (`RESULT` on H2), so that expectation SQL can name it unquoted."
  [driver :- :keyword]
  (sql.normalize/normalize-unquoted-name driver "result"))

(defn check-testable
  "Throws `::data-testing.errors/uncompilable-subject` when `measure` has no query to test: its definition reads back
  empty, names no table, names a table that no longer exists or that sync has marked inactive
  (`active-table?`, a fn of a table id, says which are active), or has other than one
  aggregation. Nil `measure` passes."
  ([measure]
   (check-testable measure data-testing.db/active-table-exists?))
  ([{:keys [definition] :as measure} active-table?]
   (when measure
     (when (empty? definition)
       (throw (data-testing.errors/ex
               ::data-testing.errors/uncompilable-subject
               (tru "The measure''s definition is empty or unreadable, so there is no query to test.")
               {})))
     (let [table-id (lib/primary-source-table-id definition)]
       (when-not table-id
         (throw (data-testing.errors/ex
                 ::data-testing.errors/uncompilable-subject
                 (tru "The measure''s definition names no table, so there is no query to test.")
                 {})))
       (when-not (active-table? table-id)
         (throw (data-testing.errors/ex
                 ::data-testing.errors/uncompilable-subject
                 (tru "The measure''s table no longer exists, so there is no query to test.")
                 {}))))
     (when-not (= 1 (count (lib/aggregations definition)))
       (throw (data-testing.errors/ex
               ::data-testing.errors/uncompilable-subject
               (tru "The measure''s definition has {0} aggregations, and a measure test needs exactly one."
                    (count (lib/aggregations definition)))
               {}))))))

(mu/defn- with-output-column :- ::lib.schema/query
  "`definition`, a query with one aggregation, with that aggregation named [[output-column]] of `driver`."
  [definition :- ::lib.schema/query
   driver     :- :keyword]
  (let [[aggregation] (lib/aggregations definition)]
    (lib/replace-clause definition aggregation (lib/with-expression-name aggregation (output-column driver)))))

(mu/defmethod data-testing.subject/subject-plan :measure :- ::data-testing.subject/subject-plan
  [subject-type
   {:keys [definition] measure-name :name} :- ::data-testing.subject/measure
   test-definition                         :- ::data-testing.subject/definition]
  (data-testing.subject/ensure-no-parameters subject-type test-definition)
  (let [database (data-testing.subject/testable-database (lib/database-id definition))]
    (data-testing.subject/query-output-plan
     database
     (data-testing.subject/compile-query (with-output-column definition (keyword (:engine database))))
     measure-name)))
