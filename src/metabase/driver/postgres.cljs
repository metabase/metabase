(ns metabase.driver.postgres
  "A ClojureScript shim of the JVM namespace `metabase.driver.postgres`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]): the PostgreSQL driver, with only its SQL, which is in
  [[metabase.driver.postgres.query-processor]]. The JVM never loads this file."
  (:require
   [metabase.driver :as driver]
   [metabase.driver.postgres.query-processor]
   [metabase.driver.sql-jdbc]
   [metabase.driver.sql.query-processor.like-escape-char-built-in :as like-escape-char-built-in]))

(comment metabase.driver.postgres.query-processor/keep-me
         metabase.driver.sql-jdbc/keep-me)

;; the parents that the driver has on the JVM
(driver/register! :postgres, :parent #{:sql-jdbc ::like-escape-char-built-in/like-escape-char-built-in})
