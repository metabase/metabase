(ns metabase.driver.sql
  "A ClojureScript shim of the JVM namespace `metabase.driver.sql`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]): the generic `:sql` driver, with only what compiling a query to SQL
  uses. The JVM never loads this file."
  (:require
   [metabase.driver :as driver]
   [metabase.driver.sql.pivot]
   [metabase.driver.sql.query-processor :as sql.qp]
   [metabase.lib.schema :as lib.schema]
   [metabase.util.malli :as mu]))

;; loading this namespace adds the method that compiles a `:pivot`
(comment metabase.driver.sql.pivot/keep-me)

(driver/register! :sql, :abstract? true)

(mu/defmethod driver/mbql->native :sql
  [driver :- :keyword
   query  :- ::lib.schema/query]
  (sql.qp/mbql->native driver query))
