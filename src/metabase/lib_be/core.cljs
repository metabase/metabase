(ns metabase.lib-be.core
  "A ClojureScript shim of the JVM namespace `metabase.lib-be.core`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that preprocessing a query uses. The JVM never
  loads this file.

  The tool has no settings of its own. A setting here has the value that a Metabase with the default settings has,
  or the value that the metadata provider of the query in the store gives for it."
  (:require
   [metabase.lib.date-time :as lib.date-time]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.query-processor.store :as qp.store]
   [metabase.util.malli :as mu]))

(mu/defn enable-nested-queries :- :boolean
  "Whether a saved question or a model can be the source of a query. It can."
  []
  true)

(mu/defn time-config :- ::lib.schema.common/time-config
  "The `time-config` map that date and time functions take, from the settings of the metadata provider of the query
  in the store."
  []
  (lib.date-time/config (qp.store/metadata-provider)))

(mu/defn start-of-week :- [:enum :monday :tuesday :wednesday :thursday :friday :saturday :sunday]
  "The day that a week starts on: the `:start-of-week` setting of the metadata provider of the query in the store,
  and Sunday when it has none."
  []
  (:start-of-week (time-config)))
