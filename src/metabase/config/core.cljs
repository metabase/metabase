(ns metabase.config.core
  "A ClojureScript shim of the JVM namespace `metabase.config.core`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file.")

(def is-dev?
  "Whether this is a development build. It never is: the checks behind this flag are for developers of Metabase."
  false)

(def is-test?
  "Whether this is a test run."
  false)
