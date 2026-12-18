(ns metabase.driver.util
  "A ClojureScript shim of the JVM namespace `metabase.driver.util`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file."
  (:require
   [metabase.driver :as driver]
   [metabase.util.malli :as mu]))

(mu/defn database->driver :- :keyword
  "The driver of `database`, which is the metadata of a database."
  [database :- [:map [:engine [:or :keyword :string]]]]
  (keyword (:engine database)))

(mu/defn features :- [:set :keyword]
  "The features that `driver` supports. `database` is not asked: see [[metabase.driver/features]]."
  [driver    :- :keyword
   _database :- [:maybe :map]]
  (driver/features driver))

(mu/defn supports? :- :boolean
  "Whether `driver` supports `feature`."
  [driver   :- :keyword
   feature  :- :keyword
   database :- [:maybe :map]]
  (driver/database-supports? driver feature database))
