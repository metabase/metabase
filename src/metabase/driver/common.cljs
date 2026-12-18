(ns metabase.driver.common
  "A ClojureScript shim of the JVM namespace `metabase.driver.common`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file."
  (:require
   [metabase.driver :as driver]
   [metabase.lib-be.core :as lib-be]
   [metabase.util.malli :as mu]))

(def ^:private days-of-week
  [:monday :tuesday :wednesday :thursday :friday :saturday :sunday])

(def ^:dynamic *start-of-week*
  "Overrides the start of the week, as on the JVM."
  nil)

(mu/defn start-of-week->int :- [:int {:min 0, :max 6, :error/message "Start of week integer"}]
  "The day that results start the week on, from `0` for Monday to `6` for Sunday: [[*start-of-week*]] when it is
  bound, and otherwise [[metabase.lib-be.core/start-of-week]]."
  []
  (.indexOf days-of-week (or *start-of-week* (lib-be/start-of-week))))

(mu/defn start-of-week-offset-for-day :- :int
  "Like [[start-of-week-offset]], for the day `start-of-week`, a keyword such as `:sunday`, in place of the day that
  a driver starts the week on."
  [start-of-week :- (into [:enum] days-of-week)]
  (let [delta (- (start-of-week->int) (.indexOf days-of-week start-of-week))]
    (* (compare delta 0)
       (- 7 (abs delta)))))

(mu/defn start-of-week-offset :- :int
  "The offset that turns a day of the week from 1 to 7, as `driver` numbers it with 1 for
  [[metabase.driver/db-start-of-week]], into a day of the week from 1 to 7 with 1 for the day that results start the
  week on. See the JVM function for an example."
  [driver :- :keyword]
  (start-of-week-offset-for-day (driver/db-start-of-week driver)))
