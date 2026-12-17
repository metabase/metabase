(ns metabase.query-processor.timezone
  "A ClojureScript shim of the JVM namespace `metabase.query-processor.timezone`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a non-temporal query to SQL uses.
  The JVM never loads this file.

  The tool has no report timezone and no pinned clock yet."
  (:require
   [metabase.util.malli :as mu]))

(mu/defn pinned-now :- :nil
  "The moment that the clock is pinned to. The clock is never pinned here, so SQL for the current time calls the clock
  of the database."
  []
  nil)
