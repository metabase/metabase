(ns metabase.driver.common
  "A ClojureScript shim of the JVM namespace `metabase.driver.common`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file."
  (:require
   [metabase.util.malli :as mu]))

(def ^:dynamic *start-of-week*
  "Overrides the start of the week, as on the JVM."
  nil)

(mu/defn start-of-week-offset :- :int
  "The offset between the day that `driver` starts the week on and the day that results start the week on. This is
  always 0: the tool does not compile temporal bucketing yet, and has no start-of-week setting to read."
  [_driver :- :keyword]
  0)
