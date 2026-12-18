(ns metabase.lib.schema.literal.js-joda
  "The types of js-joda values as MBQL literals, for ClojureScript code that has them where the JVM has `java.time`
  values: the query processor, once it has parsed the temporal literals of a query.
  [[metabase.lib.schema.literal.jvm]] has the same methods for the `java.time` classes.

  Lib does not load this namespace, so that the frontend does not load js-joda. The namespace that puts js-joda values
  into a query loads it."
  (:require
   ["@js-joda/core" :refer [LocalDate LocalDateTime LocalTime OffsetDateTime OffsetTime ZonedDateTime]]
   [metabase.lib.schema.expression :as expression]))

(defmethod expression/type-of-method LocalDate
  [_t]
  :type/DateTime)

(defmethod expression/type-of-method LocalTime
  [_t]
  :type/Time)

(defmethod expression/type-of-method OffsetTime
  [_t]
  :type/TimeWithTZ)

(defmethod expression/type-of-method LocalDateTime
  [_t]
  :type/DateTime)

(defmethod expression/type-of-method OffsetDateTime
  [_t]
  :type/DateTimeWithZoneOffset)

(defmethod expression/type-of-method ZonedDateTime
  [_t]
  :type/DateTimeWithZoneID)
