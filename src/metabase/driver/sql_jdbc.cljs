(ns metabase.driver.sql-jdbc
  "A ClojureScript shim of the JVM namespace `metabase.driver.sql-jdbc`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]): the abstract `:sql-jdbc` driver, with only its SQL, which is in
  [[metabase.driver.sql-jdbc.query-processor]]. The JVM never loads this file."
  (:require
   [metabase.driver :as driver]
   [metabase.driver.sql]
   [metabase.driver.sql-jdbc.query-processor]))

(comment metabase.driver.sql/keep-me
         metabase.driver.sql-jdbc.query-processor/keep-me)

(driver/register! :sql-jdbc, :parent :sql, :abstract? true)
