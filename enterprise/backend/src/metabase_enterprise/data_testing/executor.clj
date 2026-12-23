(ns metabase-enterprise.data-testing.executor
  "The one place warehouse I/O lives. Given a single test-run connection (from
  `driver/do-with-test-connection`), it creates temp tables from compiled queries, drops them, runs
  the statement of a subject that writes, and runs read-back queries. It knows nothing about tests, expectations,
  or judgment — it takes compiled queries and table names and talks to the connection.

  Kept separate from the runner (orchestration) and the compiler (pure SQL) so the module's I/O is
  in one auditable namespace."
  (:require
   [metabase-enterprise.data-testing.compile :as data-testing.compile]
   [metabase-enterprise.data-testing.schema :as data-testing.schema]
   [metabase.driver :as driver]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.query-processor.pipeline :as qp.pipeline]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

(defn- check-not-canceled
  "Throw when the run is canceled (`qp.pipeline/*canceled-chan*`). A cancel reaches a statement only once it runs, so
  each statement but a drop is preceded by this."
  []
  (when (qp.pipeline/canceled?)
    (throw (ex-info (tru "The run was stopped before this statement.") {}))))

(mu/defn create-temp-table!
  "Create the temp table `table` from the compiled `query` on `conn`."
  [driver :- :keyword
   conn   :- ::data-testing.schema/connection
   table  :- :string
   query  :- ::data-testing.compile/compiled-query]
  (check-not-canceled)
  (driver/execute-on-connection! driver conn (driver/compile-create-temp-table driver {:table table :query query})))

(mu/defn drop-temp-table!
  "Drop the temp table `table` on `conn` if it exists, logging a failure instead of throwing it."
  [driver :- :keyword
   conn   :- ::data-testing.schema/connection
   table  :- :string]
  (try
    (driver/execute-on-connection! driver conn (driver/compile-drop-temp-table driver table))
    (catch Exception e
      (log/warnf "Failed to drop data test temp table %s: %s" table (ex-message e)))))

(mu/defn execute!
  "Run the compiled statement `query` on `conn`. Returns nil. On Postgres a statement that returns rows throws; a
  driver that accepts one discards its rows."
  [driver :- :keyword
   conn   :- ::data-testing.schema/connection
   query  :- ::data-testing.compile/compiled-query]
  (check-not-canceled)
  (driver/execute-on-connection! driver conn [(:query query) (vec (:params query))])
  nil)

(mu/defn table-columns :- [:sequential ::data-testing.schema/result-column]
  "The columns of the temp table `table` on `conn`, in order, fetching no rows."
  [driver :- :keyword
   conn   :- ::data-testing.schema/connection
   table  :- :string]
  (check-not-canceled)
  (let [{:keys [query params]} (data-testing.compile/columns-query driver table)]
    (:columns (driver/query-on-connection driver conn [query params] {:max-rows 1}))))

(mu/defn run-query
  "Run the compiled `[sql params]` `query` on `conn`, returning `{:rows :columns}`."
  [driver   :- :keyword
   conn     :- ::data-testing.schema/connection
   query    :- [:tuple :string [:maybe [:sequential ::lib.schema.common/field-value]]]
   max-rows :- :int]
  (check-not-canceled)
  (driver/query-on-connection driver conn query {:max-rows max-rows}))
