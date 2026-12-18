(ns metabase.query-processor.timezone
  "A ClojureScript shim of the JVM namespace `metabase.query-processor.timezone`, for the `mbql-compile` tool
  ([[metabase.query-processor.mbql-compile]]). It has only the vars that compiling a query to SQL uses. The JVM never
  loads this file.

  The JVM reads the report timezone from a setting of the instance, and falls back on the timezone of its host. Here
  the report timezone is the `:report-timezone` setting of the metadata provider of the query, and the timezone of
  the host is taken to be UTC, so that a query compiles to the same SQL on every machine."
  (:require
   [java-time.api :as t]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.query-processor.store :as qp.store]
   [metabase.util.js-joda :as u.js-joda]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]))

;; Dynamic because its readers, [[metabase.driver.sql.query-processor/current-datetime-honeysql-form]]'s dispatch and
;; [[now]], run deep inside a compile and cannot take the pin as an argument. The JVM namespace has the same var.
(def ^:private ^:dynamic *pinned-now* nil)

(mu/defn- valid-timezone-id :- [:maybe :string]
  "`timezone-id` when it is the ID of a timezone, and nil otherwise."
  [timezone-id :- [:maybe :string]]
  (when (seq timezone-id)
    (try
      (t/zone-id timezone-id)
      timezone-id
      (catch :default _
        (log/warnf "Invalid timezone ID '%s'" timezone-id)
        nil))))

(mu/defn results-timezone-id :- :string
  "The timezone that the query in the store is compiled for, as on the JVM: the report timezone, if the metadata
  provider has one and the current driver can set the timezone of a session; otherwise the timezone of the database,
  if its metadata has one; otherwise UTC, which stands in for the timezone of the host."
  []
  (let [metadata-provider (qp.store/metadata-provider)
        database          (lib.metadata/database metadata-provider)]
    (or (when (driver.u/supports? driver/*driver* :set-timezone database)
          (valid-timezone-id (lib.metadata/setting metadata-provider :report-timezone)))
        (valid-timezone-id (:timezone database))
        "UTC")))

(mu/defn pinned-now :- [:maybe ::u.js-joda/temporal]
  "The moment that [[do-with-pinned-now]] fixed as the current one, or nil when the clock is not pinned."
  []
  *pinned-now*)

(mu/defn do-with-pinned-now
  "Call `thunk` with `instant` standing for the current moment: [[now]] returns it, and SQL compilation writes it as a
  literal where it would write the database's current-time function. The JVM namespace also has a macro for this,
  `with-pinned-now`, and a shim cannot have a macro of its own."
  [instant :- ::u.js-joda/temporal
   thunk   :- fn?]
  (binding [*pinned-now* instant]
    (thunk)))

(mu/defn now :- ::u.js-joda/temporal
  "The current moment as a `ZonedDateTime` in the results timezone, e.g. for relative datetime calculations. The
  moment is the one that [[do-with-pinned-now]] fixed, if any."
  []
  (t/zoned-date-time (or *pinned-now* (t/instant)) (t/zone-id (results-timezone-id))))
