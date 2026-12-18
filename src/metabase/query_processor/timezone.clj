(ns metabase.query-processor.timezone
  "Functions for fetching the timezone for the current query."
  (:require
   [java-time.api :as t]
   [metabase.config.core :as config]
   [metabase.driver :as driver]
   [metabase.driver.util :as driver.u]
   [metabase.lib.metadata :as lib.metadata]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   ;; the legacy QP pipeline still conveys the metadata provider via the ambient store; no MBQL 5 path yet
   ^{:clj-kondo/ignore [:deprecated-namespace]} [metabase.query-processor.store :as qp.store]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   ;; ms/InstanceOf validates a Toucan Database instance; lib.schema has no equivalent
   ^{:clj-kondo/ignore [:discouraged-namespace]} [metabase.util.malli.schema :as ms])
  (:import
   (java.time Instant ZoneId ZonedDateTime)))

(set! *warn-on-reflection* true)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *report-timezone-id-override* nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *database-timezone-id-override* nil)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *results-timezone-id-override* nil)

;; Dynamic because its readers, [[metabase.driver.sql.query-processor/current-datetime-honeysql-form]]'s dispatch and
;; [[now]], run deep inside a compile and cannot take the pin as an argument.
#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:private ^:dynamic *pinned-now* nil)

;; TODO - consider making this `metabase.util.date-2/the-timezone-id`
(defn- valid-timezone-id [timezone-id]
  (when (and (string? timezone-id)
             (seq timezone-id))
    (try
      (t/zone-id timezone-id)
      timezone-id
      (catch Throwable _
        (log/warnf "Invalid timezone ID '%s'" timezone-id)
        nil))))

(defn- report-timezone-id* []
  (or *report-timezone-id-override*
      (driver/report-timezone)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                Public Interface                                                |
;;; +----------------------------------------------------------------------------------------------------------------+

(mr/def ::database
  [:or
   ::lib.schema.metadata/database
   (ms/InstanceOf :model/Database)
   [:= ::db-from-store]])

(mu/defn report-timezone-id-if-supported
  "Timezone ID for the report timezone, if the current driver and database supports it. (If the current driver supports it, this is
  bound by the `bind-effective-timezone` middleware.)"
  (^String []
   (report-timezone-id-if-supported driver/*driver* (lib.metadata/database (qp.store/metadata-provider))))

  (^String [driver   :- :keyword
            database :- ::database]
   (when-let [database (if (= database ::db-from-store)
                         (when (qp.store/initialized?)
                           (lib.metadata/database (qp.store/metadata-provider)))
                         database)]
     (when (driver.u/supports? driver :set-timezone database)
       (valid-timezone-id (report-timezone-id*))))))

(defn database-timezone-id
  "The timezone that the current database is in, as determined by the most recent sync."
  (^String []
   (database-timezone-id ::db-from-store))

  (^String [database]
   (valid-timezone-id
    (or *database-timezone-id-override*
        (let [database (if (= database ::db-from-store)
                         (when (qp.store/initialized?)
                           (lib.metadata/database (qp.store/metadata-provider)))
                         database)]
          (:timezone database))))))

(defn system-timezone-id
  "The system timezone of this Metabase instance."
  ^String []
  (.. (t/system-clock) getZone getId))

(defn schedule-timezone-id
  "The timezone that the cron schedules of notifications and pulses run in: the report timezone, else the system
  timezone."
  ^String []
  (or (driver/report-timezone)
      (system-timezone-id)
      "UTC"))

(mu/defn same-zone-rules? :- :boolean
  "Whether two timezone IDs describe identical rules, e.g. `US/Pacific` and `America/Los_Angeles`, or `UTC` and
  `Etc/UTC`. Throws if either ID is not a valid timezone ID."
  [zone-id-1 :- :string
   zone-id-2 :- :string]
  (= (.getRules ^ZoneId (t/zone-id zone-id-1))
     (.getRules ^ZoneId (t/zone-id zone-id-2))))

(defn requested-timezone-id
  "The timezone that we would *like* to run a query in, regardless of whether we are actually able to do so. This is
  always equal to the value of the `report-timezone` Setting (if it is set), otherwise the database timezone (if known),
  otherwise the system timezone."
  ^String []
  (valid-timezone-id (report-timezone-id*)))

(mu/defn results-timezone-id :- :string
  "The timezone that a query is actually ran in ­ report timezone, if set and supported by the current driver;
  otherwise the timezone of the database (if known), otherwise the system timezone. Guaranteed to always return a
  timezone ID,­ never returns `nil`."
  (^String []
   (results-timezone-id driver/*driver* ::db-from-store))

  (^String [database :- ::database]
   (results-timezone-id (:engine database) database))

  (^String [driver   :- :keyword
            database :- ::database
            & {:keys [use-report-timezone-id-if-unsupported?]
               :or   {use-report-timezone-id-if-unsupported? false}}
            :- [:maybe [:map {:closed true}
                        [:use-report-timezone-id-if-unsupported? {:optional true} [:maybe :boolean]]]]]
   (valid-timezone-id
    (or (valid-timezone-id *results-timezone-id-override*)
        (if use-report-timezone-id-if-unsupported?
          (valid-timezone-id (report-timezone-id*))
          (report-timezone-id-if-supported driver database))
        ;; don't actually fetch DB from store unless needed — that way if `*results-timezone-id-override*` is set we
        ;; don't need to init a store during tests
        (database-timezone-id database)
        ;; NOTE: if we don't have an explicit report-timezone then use the JVM timezone
        ;;       this ensures alignment between the way dates are processed by JDBC and our returned data
        ;;       GH issues: #2282, #2035
        (system-timezone-id)))))

(mu/defn pinned-now :- [:maybe (ms/InstanceOfClass Instant)]
  "The moment [[with-pinned-now]] fixed as the current one, or nil when the clock is not pinned."
  []
  *pinned-now*)

(mu/defn do-with-pinned-now
  "Call `thunk` with `instant` standing for the current moment: [[now]] returns it, and SQL compilation writes it as a
  literal where it would write the database's current-time function."
  [instant :- (ms/InstanceOfClass Instant)
   thunk   :- fn?]
  (binding [*pinned-now* instant]
    (thunk)))

(defmacro with-pinned-now
  "Run `body` with `instant` standing for the current moment. See [[do-with-pinned-now]]."
  [instant & body]
  `(do-with-pinned-now ~instant (fn [] ~@body)))

(def ^ZonedDateTime now
  "Get the current moment in time adjusted to the results timezone ID, e.g. for relative datetime calculations. The
  moment is the one [[with-pinned-now]] fixed, if any."
  (comp (fn [timezone-id]
          (t/zoned-date-time (or *pinned-now* (t/instant)) (t/zone-id timezone-id)))
        results-timezone-id))

;; normally I'd do this inline with the `def` form above but it busts Eastwood
(when config/is-dev?
  (alter-meta! #'now assoc :arglists (:arglists (meta #'results-timezone-id))))
