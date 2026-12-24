;; grandfathered two-segment ns; third-party drivers depend on this exact name
#_{:clj-kondo/ignore [:metabase/namespace-name]}
(ns metabase.driver
  "Metabase Drivers handle various things we need to do with connected data warehouse databases, including things like
   introspecting their schemas and processing and running MBQL queries. Drivers must implement some or all of the
   multimethods defined below, and register themselves with a call to [[metabase.driver/register!]].

   SQL-based drivers can use the `:sql` driver as a parent, and JDBC-based SQL drivers can use `:sql-jdbc`. Both of
   these drivers define additional multimethods that child drivers should implement; see [[metabase.driver.sql]] and
   [[metabase.driver.sql-jdbc]] for more details."
  (:refer-clojure :exclude [mapv empty?])
  (:require
   ;; loaded for the `ManyToManyChannel` class used in `::execute-reducible-query.context`
   [clojure.core.async.impl.channels]
   [clojure.java.io :as io]
   [clojure.set :as set]
   [clojure.string :as str]
   [metabase.auth-provider.core :as auth-provider]
   [metabase.classloader.core :as classloader]
   [metabase.driver.impl :as driver.impl]
   [metabase.driver.settings]
   [metabase.lib.schema :as lib.schema]
   [metabase.lib.schema.common :as lib.schema.common]
   [metabase.lib.schema.metadata :as lib.schema.metadata]
   [metabase.query-processor.error-type :as qp.error-type]
   [metabase.util :as u]
   [metabase.util.http :as u.http]
   [metabase.util.i18n :refer [tru]]
   [metabase.util.json :as json]
   [metabase.util.log :as log]
   [metabase.util.malli :as mu]
   [metabase.util.malli.registry :as mr]
   [metabase.util.malli.schema :as ms]
   [metabase.util.performance :as perf :refer [empty? mapv]]
   [potemkin :as p])
  (:import
   (clojure.core.async.impl.channels ManyToManyChannel)))

(set! *warn-on-reflection* true)

(comment metabase.driver.settings/keep-me)

(p/import-vars
 [metabase.driver.settings
  report-timezone
  report-timezone!])

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                 Current Driver                                                 |
;;; +----------------------------------------------------------------------------------------------------------------+

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *driver*
  "Current driver (a keyword such as `:postgres`) in use by the Query Processor/tests/etc. Bind this with `with-driver`
  below. The QP binds the driver this way in the `bind-driver` middleware."
  nil)

(declare the-driver)

(defn do-with-driver
  "Impl for `with-driver`."
  [driver f]
  {:pre [(keyword? driver)]}
  (binding [*driver* (the-driver driver)]
    (f)))

(defmacro with-driver
  "Bind current driver to `driver` and execute `body`.

    (driver/with-driver :postgres
      ...)"
  {:style/indent 1}
  [driver & body]
  `(do-with-driver ~driver (fn [] ~@body)))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                             Driver Registration / Hierarchy / Multimethod Dispatch                             |
;;; +----------------------------------------------------------------------------------------------------------------+

(p/import-vars [driver.impl hierarchy register! initialized?])

(add-watch
 #'hierarchy
 nil
 (fn [_key _ref _old-state _new-state]
   (when (not= hierarchy driver.impl/hierarchy)
     ;; this is a dev-facing error so no need to i18n it.
     (throw (Exception. (str "Don't alter #'metabase.driver/hierarchy directly, since it is imported from "
                             "metabase.driver.impl. Alter #'metabase.driver.impl/hierarchy instead if you need to "
                             "alter the var directly."))))))

(defn available?
  "Is this driver available for use? (i.e. should we show it as an option when adding a new database?) This is `true`
  for all registered, non-abstract drivers and false everything else.

  Note that an available driver is not necessarily initialized yet; for example lazy-loaded drivers are *registered*
  when Metabase starts up (meaning this will return `true` for them) and only initialized when first needed."
  [driver]
  ((every-pred driver.impl/registered? driver.impl/concrete?) driver))

(defn the-driver
  "Like [[clojure.core/the-ns]]. Converts argument to a keyword, then loads and registers the driver if not already done,
  throwing an Exception if it fails or is invalid. Returns keyword. Note that this does not necessarily mean the
  driver is initialized (e.g., its full implementation and deps might not be loaded into memory) -- see also
  [[the-initialized-driver]].

  This is useful in several cases:

    ;; Ensuring a driver is loaded & registered
    (isa? driver/hierarchy (the-driver :postgres) (the-driver :sql-jdbc)

    ;; Accepting either strings or keywords (e.g., in API endpoints)
    (the-driver \"h2\") ; -> :h2

    ;; Ensuring a driver you are passed is valid
    (t2/insert! Database :engine (name (the-driver driver)))

    (the-driver :postgres) ; -> :postgres
    (the-driver :baby)     ; -> Exception"
  [driver]
  {:pre [((some-fn keyword? string?) driver)]}
  (classloader/the-classloader)
  (let [driver (keyword driver)]
    (driver.impl/load-driver-namespace-if-needed! driver)
    driver))

(defn add-parent!
  "Add a new parent to `driver`."
  [driver new-parent]
  (when-not *compile-files*
    (driver.impl/load-driver-namespace-if-needed! driver)
    (driver.impl/load-driver-namespace-if-needed! new-parent)
    (alter-var-root #'driver.impl/hierarchy derive driver new-parent)))

(defn- dispatch-on-uninitialized-driver
  "Dispatch function to use for driver multimethods. Dispatches on first arg, a driver keyword; loads that driver's
  namespace if not already done. DOES NOT INITIALIZE THE DRIVER.

  Driver multimethods for abstract drivers like `:sql` or `:sql-jdbc` should use [[dispatch-on-initialized-driver]] to
  ensure the driver is initialized (i.e., its method implementations will be loaded)."
  [driver & _]
  (the-driver driver))

(declare initialize!)

(mu/defn the-initialized-driver
  "Like [[the-driver]], but also initializes the driver if not already initialized."
  [driver :- [:or :keyword :string]]
  (let [driver (keyword driver)]
    ;; Fastpath: an initialized driver `driver` is always already registered. Checking for `initialized?` is faster
    ;; than doing the `registered?` check inside `load-driver-namespace-if-needed!`.
    (when-not (driver.impl/initialized? driver)
      (driver.impl/load-driver-namespace-if-needed! driver)
      (driver.impl/initialize-if-needed! driver initialize!))
    driver))

(defn dispatch-on-initialized-driver
  "Like [[dispatch-on-uninitialized-driver]], but guarantees a driver is initialized before dispatch. Prefer
  [[the-driver]] for trivial methods that should do not require the driver to be initialized (e.g., ones that simply
  return information about the driver, but do not actually connect to any databases.)"
  [driver & _]
  (the-initialized-driver driver))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                       Interface (Multimethod Definitions)                                       |
;;; +----------------------------------------------------------------------------------------------------------------+

;; Methods a driver can implement. Not all of these are required; some have default implementations immediately below
;; them.
;;
;; SOME TIPS:
;;
;; To call the Clojure equivalent of the superclass implementation of a method, use `get-method` with the parent driver:
;;
;;    (driver/register-driver! :my-driver, :parent :sql-jdbc)
;;
;;    (defmethod driver/describe-table :my-driver [driver database table]
;;      (-> ((get-method driver/describe-table :sql-jdbc) driver database table)
;;          (update :tables add-materialized-views)))
;;
;; Make sure to pass along the `driver` parameter-as when you call other methods, rather than hardcoding the name of
;; the current driver (e.g. `:my-driver` in the example above). This way if other drivers use your driver as a parent
;; in the future their implementations of any methods called by those methods will get used.

(defmulti initialize!
  "DO NOT CALL THIS METHOD DIRECTLY. Called automatically once and only once the first time a non-trivial driver method
  is called; implementers should do one-time initialization as needed (for example, registering JDBC drivers used
  internally by the driver.)

  'Trivial' methods include a tiny handful of ones like [[connection-properties]] that simply provide information
  about the driver, but do not connect to databases; these can be be supplied, for example, by a Metabase plugin
  manifest file (which is supplied for lazy-loaded drivers). Methods that require connecting to a database dispatch
  off of [[the-initialized-driver]], which will initialize a driver if not already done so.

  You will rarely need to write an implementation for this method yourself. A lazy-loaded driver (like most of the
  Metabase drivers in v1.0 and above) are automatically given an implementation of this method that performs the
  `init-steps` specified in the plugin manifest (such as loading namespaces in question).

  If you do need to implement this method yourself, you do not need to call parent implementations. We'll take care of
  that for you."
  {:added "0.32.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver)
;; VERY IMPORTANT: Unlike all other driver multimethods, we DO NOT use the driver hierarchy for dispatch here. Why?
;; We do not want a driver to inherit parent drivers' implementations and have those implementations end up getting
;; called multiple times. If a driver does not implement `initialize!`, *always* fall back to the default no-op
;; implementation.
;;
;; `initialize-if-needed!` takes care to make sure a driver's parent(s) are initialized before initializing a driver.

(defmethod initialize! :default [_]) ; no-op

(defmulti display-name
  "A nice name for the driver that we'll display to in the admin panel, e.g. \"PostgreSQL\" for `:postgres`. Default
  implementation capitializes the name of the driver, e.g. `:oracle` becomes \"Oracle\".

  When writing a driver that you plan to ship as a separate, lazy-loading plugin (including core drivers packaged this
  way, like SQLite), you do not need to implement this method; instead, specify it in your plugin manifest, and
  `lazy-loaded-driver` will create an implementation for you. Probably best if we only have one place where we set
  values for this."
  {:added "0.32.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmethod display-name :default [driver]
  (str/capitalize (name driver)))

(defmulti contact-info
  "The contact information for the driver"
  {:changelog-test/ignore true :added "0.43.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmethod contact-info :default
  [_]
  nil)

(defmulti llm-sql-dialect-resource
  "Returns the resource path for dialect-specific LLM prompt instructions,
   or nil if no dialect-specific instructions exist for this driver."
  {:added "0.59.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmethod llm-sql-dialect-resource :default [_] nil)

(def disallowed-db-detail-keys
  "Low-level JDBC keys that should not appear in database connection details."
  #{"classname" "subprotocol" "connection-uri" "subname" "init"})

(defn sanitize-db-details
  "Remove [[disallowed-db-detail-keys]] from a database details map."
  [details]
  (when (map? details)
    (into {} (remove (fn [[k _]] (disallowed-db-detail-keys (u/lower-case-en (name k))))) details)))

(defn dispatch-on-initialized-driver-safe-keys
  "Dispatch on initialized driver, except checks for `classname`,
  `subprotocol`, `connection-uri` in the details map in order to
  prevent a mismatch in spec type vs driver."
  [driver details-map]
  (let [ks (->> details-map keys
                (map name)
                (map u/lower-case-en) set)]
    (let [invalid (set/intersection ks disallowed-db-detail-keys)]
      (when (seq invalid)
        (throw (ex-info (str "Cannot specify " (str/join ", " (sort invalid)) " in details map")
                        {:invalid-keys invalid}))))
    (dispatch-on-initialized-driver driver)))

(defmulti can-connect?
  "Check whether we can connect to a `Database` with `details-map` and perform a simple query. For example, a SQL
  database might try running a query like `SELECT 1;`. This function should return truthy if a connection to the DB
  can be made successfully, otherwise it should return falsey or throw an appropriate Exception. Exceptions if a
  connection cannot be made. Throw an `ex-info` containing a truthy `::can-connect-message?` in `ex-data`
  in order to suppress logging expected driver validation messages during setup."
  {:added "0.32.0" :arglists '([driver details])}
  dispatch-on-initialized-driver-safe-keys
  :hierarchy #'hierarchy)

(defmulti validate-db-details!
  "Throw if `details` are unsafe to persist for `driver`, independent of whether the database is currently reachable."
  {:added "0.57.0" :arglists '([driver details])}
  dispatch-on-initialized-driver-safe-keys
  :hierarchy #'hierarchy)

(defmethod validate-db-details! :default [_driver _details] nil)

(defmulti disallowed-connection-parameters
  "The names of client connection parameters a user may never set for this driver, whether written into
  `:additional-options` or sent as a detail key -- several drivers hand detail keys they do not recognize to the client
  as connection properties. Typically parameters whose value the client loads and instantiates as a Java class. Defaults
  to none.

  Matched as substrings of `:additional-options` and of each detail key, after normalization: case folded, percent
  escapes decoded once, and `_ . - +` and whitespace ignored. So a name here also catches its longer and disguised
  spellings (`socketFactory` covers `socketFactoryClass` and `SOCKET_FACTORY`). Enforced by
  [[metabase.driver.util/validate-connection-parameters!]], which runs when a connection is tested, a connection pool
  is created, and a Database is saved. Extend a parent's list rather than replacing it:

    (defmethod driver/disallowed-connection-parameters :mysql
      [driver]
      (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver) [\"autoDeserialize\"]))"
  {:added "0.65.0" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod disallowed-connection-parameters :default
  [_driver]
  [])

(defmulti url-building-detail-keys
  "The connection-detail keys whose values this driver splices into its connection URL.
  [[metabase.driver.util/validate-connection-parameters!]] refuses a value of one of these that contains a URL
  separator, even percent-encoded, so it cannot start a client parameter of its own.

  Defaults to `[:host :port :db :dbname :catalog :account]`. Override it when one of those keys is not spliced into a
  URL, such as one holding a whole connection string or a file path."
  {:added "0.66.0" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod url-building-detail-keys :default
  [_driver]
  [:host :port :db :dbname :catalog :account])

(def default-host-detail-keys
  "Detail keys that hold a warehouse host across the drivers we ship. `:host` is the near-universal one;
  `:hostname` is Athena's."
  [:host :hostname])

(defmulti connection-hosts
  "Return a collection of the hosts (hostnames or IP literals) that Metabase will open a network connection to
  when connecting to a database with `details`.

  The default implementation reads the usual `:host`/`:hostname` detail keys, tolerating values written as a URL, a
  `host:port` pair, a bracketed IPv6 literal, or a comma-separated list. Concrete drivers should implement this
  explicitly so their complete connection behavior remains auditable, including hosts from connection URIs and fixed
  or derived vendor endpoints.

  Returning an empty collection says these details name nowhere at all. Under a network policy other than `allow-all`
  that is a refusal, unless the driver is `:h2` or `:sqlite` or derives from one of them. Details that merely leave
  the host out still name somewhere: a client substitutes a default of its own, which is why the `:sql-jdbc`
  implementation reads the connection string it builds rather than the details alone. When the hosts cannot be worked
  out, throw; Metabase turns that into a refusal."
  {:added "0.58.23" :arglists '([driver details])}
  dispatch-on-initialized-driver-safe-keys
  :hierarchy #'hierarchy)

(defn hosts-from-details
  "Extract and normalize hostnames from the values of `detail-keys` in `details`. Helper for
  [[connection-hosts]] implementations."
  [details detail-keys]
  (into []
        (comp (map details)
              (filter string?)
              (mapcat #(str/split % #","))
              (keep u.http/->hostname))
        detail-keys))

(defmethod connection-hosts :default
  [_driver details]
  (hosts-from-details details default-host-detail-keys))

(defmulti host-carrying-parameters
  "The names of connection parameters that can name a host this driver's client will connect to -- a proxy, a failover
  partner, a token or attestation endpoint, an alternate API endpoint. Defaults to none.

  These are the parameters of the *client*, not Metabase's connection-property names: whatever ends up in the
  connection string or property map, including anything a user writes into `:additional-options`. A client honors a
  host named here in preference to the one it was handed, so what this returns decides which values
  [[connection-parameter-hosts]] resolves.

  To find them, ask the driver: `java.sql.Driver/getPropertyInfo` enumerates every parameter a JDBC client accepts, and
  `metabase.driver.sql-jdbc.connection-parameter-hosts-test` fails on one whose name looks host-ish and appears
  neither here nor in [[non-host-parameters]]. Prefer declaring a parameter you are unsure about."
  {:added "0.58.23" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod host-carrying-parameters :default
  [_driver]
  [])

(defmulti non-host-parameters
  "The names of connection parameters that read as though they might carry a host -- they mention a host, a server, an
  address, an endpoint -- but have been checked and do not name anywhere the client connects: a certificate's expected
  hostname, a Kerberos principal, a local bind address, a proxy's port, a boolean.

  Declaring one is a record that somebody looked, so the next reader does not have to look again, and so a parameter
  that shows up later is not mistaken for one already accounted for. Nothing reads this at connection time; it exists
  so [[host-carrying-parameters]] can be checked for completeness against what the client says it accepts."
  {:added "0.58.23" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod non-host-parameters :default
  [_driver]
  [])

(defmulti connection-parameter-hosts
  "Hosts named by parameters of the connection string or property map the driver hands to its client, once `details`,
  `:additional-options`, and any driver-specific rewriting have been folded in. Defaults to none.

  Separate from [[connection-hosts]] because a client typically honors a host named in its parameters *over* the one
  in the connection string it was given, so these are hosts a connection may open no matter what the details say. An
  SSH tunnel rewrites the host detail but not these, so they are checked even when a tunnel is in use.

  Drivers rarely implement this: the `:sql-jdbc` method builds the connection spec and reads the parameters a driver
  names in [[host-carrying-parameters]] out of it, which is the declaration a driver author writes instead. Implement
  it only when the connection string is somewhere that method cannot see."
  {:added "0.58.23" :arglists '([driver details])}
  dispatch-on-initialized-driver-safe-keys
  :hierarchy #'hierarchy)

(defmethod connection-parameter-hosts :default
  [_driver _details]
  [])

(defmulti routes-connection-through-ssh-tunnel?
  "Whether `driver` opens its warehouse connection through the SSH tunnel described by the `:tunnel-*` details, so that
  Metabase connects to `:tunnel-host` and the tunnel server resolves the warehouse host on the far side.

  Connection details are an open map, so any driver's details can carry `:tunnel-enabled` whether or not the driver
  does anything with it. This says whether it does: for a driver that does not, the `:tunnel-*` details are inert and
  it is [[connection-hosts]] that describes where the connection really goes.

  Defaults to false, and to true for `:sql-jdbc` (whose connection pool opens the tunnel for every driver beneath it).
  A non-`:sql-jdbc` driver that opens a tunnel itself must say so."
  {:added "0.58.23" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod routes-connection-through-ssh-tunnel? :default  [_driver] false)
(defmethod routes-connection-through-ssh-tunnel? :sql-jdbc [_driver] true)

(defmulti dbms-version
  "Return a map containing information that describes the version of the DBMS. This typically includes a
  `:version` containing the (semantic) version of the DBMS as a string and potentially a `:flavor`
  specifying the flavor like `MySQL` or `MariaDB`."
  {:changelog-test/ignore true :added "0.46.0" :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

;; Some drivers like BigQuery or Snowflake cannot provide a meaningful stable version.
(defmethod dbms-version :default
  [_ _]
  nil)

(defmulti do-with-resilient-connection
  "Execute function `f` within a context that may recover (on-demand) from connection failures.
  `f` must be eager."
  {:added "0.55.9" :arglists '([driver database f])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod do-with-resilient-connection
  ::driver
  [driver database f] (f driver database))

(defmulti describe-database*
  "Impl multimethod for [[describe-database]]"
  {:added "0.56.3" :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti describe-database
  "Return a map containing information that describes all of the tables in a `database`, an instance of the `Database`
  model. It is expected that this function will be performant and avoid draining meaningful resources of the database.
  Results should match the `:metabase.sync.schema/database-metadata` schema.
  Multimethod for backwards compatibility, but should not be extended directly, should instead implement [[describe-database*]].
  Default impl invokes [[describe-database*]] wrapped in [[do-with-resilient-connection]]"
  {:added "0.32.0" :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod describe-database
  ::driver
  [driver database]
  (do-with-resilient-connection driver database describe-database*))

(defmulti describe-table
  "Return a map containing a single field `:fields` that describes the fields in a `table`. `database` will be an
  instance of the `Database` model; and `table`, an instance of the `Table` model. It is expected that this function
  will be performant and avoid draining meaningful resources of the database. The value of `:fields` should be a set of
  values matching the `:metabase.sync.schema/table-metadata-field` schema."
  {:added "0.32.0" :arglists '([driver database table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti describe-fields
  "Returns a reducible collection of maps, each containing information about fields. It includes which keys are
  primary keys, but not foreign keys. It does not include nested fields (e.g. fields within a JSON column).

  Takes keyword arguments to narrow down the results to a set of
  `schema-names` or `table-names`.

  Results match `:metabase.sync.schema/field-metadata-entry`.
  Results are optionally filtered by `schema-names` and `table-names` provided.
  Results are ordered by `table-schema`, `table-name`, and `database-position` in ascending order."
  {:added    "0.49.1"
   :arglists '([driver database & {:keys [schema-names table-names]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti describe-table-indexes
  "Returns a set of map containing information about the indexes of a table.
  Currently we only sync single column indexes or the first column of a composite index.
  Results should match the `:metabase.sync.schema/table-index-metadata` schema."
  {:added "0.49.0" :arglists '([driver database table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti describe-indexes
  "Returns a reducible collection of maps, each containing information about the indexes of a database.
  Currently we only sync single column indexes or the first column of a composite index. We currently only support
   indexes on unnested fields (i.e., where parent_id is null).

  Takes keyword arguments to narrow down the results to a set of
  `schema-names` or `table-names`.

  Results match `:metabase.sync.schema/field-index-metadata`.
  Results are optionally filtered by `schema-names` and `table-names` provided."
  {:added "0.51.4" :arglists '([driver database & {:keys [schema-names table-names]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti escape-entity-name-for-metadata
  "escaping for when calling `.getColumns` or `.getTables` on table names or schema names. Useful for when a database
  driver has difference escaping rules for table or schema names when used from metadata.

  For example, oracle treats slashes differently when querying versus when used with `.getTables` or `.getColumns`"
  {:arglists '([driver entity-name]), :added "0.37.0"}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod escape-entity-name-for-metadata :default [_driver table-name] table-name)

(defmulti qualified-name-components
  "Which **AST identifier positions** does this driver populate when referencing a table?
  Returns an ordered subset of `#{:db :schema}`. The `:table` position is always implicit.

  These positions correspond to SQLGlot's `Table.catalog` (`:db`) and `Table.db`
  (`:schema`) AST fields — *not* warehouse vocabulary. A warehouse calling its top
  level \"database\" (e.g. ClickHouse) does **not** use the `:db` position here unless
  it emits a 3-part `catalog.schema.table` identifier; it uses `:schema` because that's
  the AST position holding the level above the table.

  Concrete mapping:
  - 1-level (`SELECT * FROM t`):           `[]`            — Mongo
  - 1-level over a catalog (`SELECT * FROM t`, but workspace remap and other
    consumers need a catalog name to route across DBs): `[:db]` — MySQL.
    The compiled SQL is still bare; this slot tells consumers MySQL has a
    meaningful database identifier (= JDBC `TABLE_CAT`) above the table.
  - 2-level (`SELECT * FROM s.t`):         `[:schema]`     — Postgres, Redshift, ClickHouse, H2, Oracle
  - 3-level (`SELECT * FROM c.s.t`):       `[:db :schema]` — Snowflake, SQL Server, BigQuery
    (Snowflake `db.schema.table`; SQL Server `db.schema.table`; BigQuery
    `project.dataset.table`).

  Used by workspace table remapping to decide:
  - which columns to populate when storing a `:model/TableRemapping` row
  - which AST positions to match against during query rewriting

  Defaults to `[:schema]` (Postgres-style)."
  {:added "0.62.0" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod qualified-name-components ::driver [_driver] [:schema])

(mr/def ::describe-fks.options
  [:maybe
   [:map
    {:closed true}
    [:schema-names {:optional true} [:maybe
                                     [:or
                                      [:sequential [:maybe :string]]
                                      [:set [:maybe :string]]]]]
    [:table-names  {:optional true} [:maybe
                                     [:or
                                      [:sequential :string]
                                      [:set :string]]]]]])

(mr/def ::describe-fks.result
  "Schema for the results for [[describe-fks]]; results are ordered by `fk-table-schema` and `fk-table-name` in
  ascending order."
  [:maybe
   [:or
    [:sequential [:ref :metabase.sync.schema/fk-metadata-entry]]
    ;; reducible sequence of FK metadata entries
    (lib.schema.common/instance-of-class clojure.lang.IReduceInit)]])

(defmulti describe-fks
  "Returns a reducible collection of maps, each containing information about foreign keys.
  Takes optional keyword arguments to narrow down the results to a set of `schema-names`
  and `table-names`.

  `database` should be a Lib-style `:metadata/database` (i.e., should use kebab-case keys, and conform to the
  `:metabase.lib.schema.metadata/database` schema).

  Results should match `::describe-fks.result`.

  Results are optionally filtered by `schema-names` and `table-names` provided; you can use the
  `::describe-fks.options` schema for the options map.

  Results should be ordered by `fk-table-schema` and `fk-table-name` in ascending order.

  This method *must* be implemented for drivers that support `:metadata/key-constraints`."
  {:added "0.49.0" :arglists '([driver database & {:keys [schema-names table-names], :as _options}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(declare database-supports?)

(mu/defmethod describe-fks ::driver :- ::describe-fks.result
  [driver           :- :keyword
   database         :- ::lib.schema.metadata/database
   & {:as _options} :- ::describe-fks.options]
  (if (database-supports? driver :metadata/key-constraints database)
    (throw (ex-info "Drivers that support :metadata/key-constraints must implement metabase.driver/describe-fks"
                    {:driver driver, :type ::qp.error-type/driver}))
    (log/warnf "metabase.driver/describe-fks should not be called for a driver that does not support :metadata/key-constraints; called for %s"
               driver))
  nil)

;;; this is no longer used but we can leave it around for not for documentation purposes. Maybe we can actually do
;;; something useful with it like write a test that validates that drivers return correct connection details?

#_(def ConnectionDetailsProperty
    "Schema for a map containing information about a connection property we should ask the user to supply when setting up
  a new database, as returned by an implementation of `connection-properties`."
    (s/constrained
     {;; The key that should be used to store this property in the `details` map.
      :name su/NonBlankString

      ;; Human-readable name that should be displayed to the User in UI for editing this field.
      :display-name su/NonBlankString

      ;; Human-readable text that gives context about a field's input.
      (s/optional-key :helper-text) s/Str

      ;; Type of this property. Defaults to `:string` if unspecified.
      ;; `:select` is a `String` in the backend.
      (s/optional-key :type) (s/enum :string :integer :boolean :password :select :text)

      ;; A default value for this field if the user hasn't set an explicit value. This is shown in the UI as a
      ;; placeholder.
      (s/optional-key :default) s/Any

      ;; Placeholder value to show in the UI if user hasn't set an explicit value. Similar to `:default`, but this value
      ;; is *not* saved to `:details` if no explicit value is set. Since `:default` values are also shown as
      ;; placeholders, you cannot specify both `:default` and `:placeholder`.
      (s/optional-key :placeholder) s/Any

      ;; Is this property required? Defaults to `false`.
      (s/optional-key :required?) s/Bool

      ;; Any options for `:select` types
      (s/optional-key :options) {s/Keyword s/Str}}
     (complement (every-pred #(contains? % :default) #(contains? % :placeholder)))
     "connection details that does not have both default and placeholder"))

(defmulti connection-properties
  "Return information about the connection properties that should be exposed to the user for databases that will use
  this driver. This information is used to build the UI for editing a Database `details` map, and for validating it on
  the backend. It should include things like `host`, `port`, and other driver-specific parameters. Each property must
  conform to the [[ConnectionDetailsProperty]] schema above.

  There are several definitions for common properties available in the [[metabase.driver.common]] namespace, such as
  `default-host-details` and `default-port-details`. Prefer using these if possible.

  Like `display-name`, lazy-loaded drivers should specify this in their plugin manifest; `lazy-loaded-driver` will
  automatically create an implementation for you."
  {:added "0.32.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmulti extra-info
  "extra driver info"
  {:added "0.56.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmethod extra-info ::driver [_] nil)

(mr/def ::execute-reducible-query.context
  [:map
   {:closed true}
   [:canceled-chan (lib.schema.common/instance-of-class ManyToManyChannel)]])

(mr/def ::execute-reducible-query.respond-fn.results-metadata.cols
  [:sequential
   [:map
    [:name          string?] ; allowed to be a blank string :(
    ;; can be `nil` when the driver has no base type for the database type, e.g. H2's `NULL`
    [:base_type     [:maybe ::lib.schema.common/base-type]]
    [:database_type ::lib.schema.common/non-blank-string]]])

(mr/def ::execute-reducible-query.respond-fn.results-metadata
  [:map
   [:cols ::execute-reducible-query.respond-fn.results-metadata.cols]])

(mr/def ::execute-reducible-query.respond-fn.rows
  [:or
   (lib.schema.common/instance-of-class clojure.lang.IReduceInit)
   [:fn {:error/message "sequential?"} sequential?]])

(mr/def ::execute-reducible-query.respond-fn
  [:=>
   [:cat ::execute-reducible-query.respond-fn.results-metadata ::execute-reducible-query.respond-fn.rows]
   ;; return value is ignored
   :any])

(defmulti execute-reducible-query
  "Execute a native query against that database and return rows that can be reduced using `transduce`/`reduce`.

  `query` is in MBQL 5 shape (`:metabase.lib.schema/native-only-query`) if the driver supports
  `:mbql-5-native-query-execution` (added in 66):

    {:stages             [{:lib/type :mbql.stage/native
                           :native   \"SELECT * FROM table WHERE id = ?\"
                           :params   [1]}]
     :qp/original-stages <original MBQL stages if this was compiled from MBQL>
     :info               ...}

  Otherwise `query` is the same native query in the Legacy MBQL shape:

    {:type               :native
     :native             {:query  \"SELECT * FROM table WHERE id = ?\"
                          :params [1]}
     :qp/original-stages <original MBQL stages if this was compiled from MBQL>
     :info               ...}

  In both shapes `:qp/original-stages` are MBQL 5 stages; the original MBQL is not converted to Legacy MBQL.

  Note that in 69 or later `query` will always be in an MBQL 5 shape as legacy shapes will be unsupported.

  `context` is a map that matches the shape of `::execute-reducible-query.context`.

  Pass metadata about the columns and the reducible object to `respond`, which has the signature

    (respond results-metadata rows)

  You can use [[metabase.query-processor.reducible/reducible-rows]] to create reducible, streaming results.

  `respond` MUST BE CALLED SYNCHRONOUSLY!!!

  Example impl:

    (defmethod reducible-query :my-driver
      [_ query context respond]
      (with-open [results (run-query! query)]
        (respond
         {:cols [{:name \"my_col\"}]}
         (qp.reducible/reducible-rows (get-row results) (context/canceled-chan context)))))"
  {:added "0.35.0", :arglists '([driver query context respond])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti query-result-metadata
  "Optional. Efficiently calculate metadata about the columns that would be returned if we were to run a
  `query` (hopefully without actually running), for example:

    (query-results-metadata
     :postgres
     {:lib/type :mbql/query
      :stages   [{:lib/type :mbql.stage/native
                  :native   \"SELECT * FROM venues WHERE id = ?\"
                  :args     [1]}]
      ...})
    =>
    [{:lib/type      :metadata/column
      :name          \"ID\"
      :database-type \"BIGINT\"
      :base-type     :type/BigInteger}
     {:lib/type      :metadata/column
      :name          \"NAME\"
      :database-type \"CHARACTER VARYING\"
      :base-type     :type/Text}
      ...]

  Metadata should be returned as a sequence of column maps matching the `:metabase.lib.schema.metadata/column` shape.

  This is needed in certain circumstances such as saving native queries before they have been run; metadata for
  MBQL-only queries can usually be determined by looking at the query itself without any driver involvement.

  If this method does need to be invoked, ideally it can calculate this information without actually having to run the
  query in question; it that is not possible, ideally we'd run a faster version of the query with the equivalent of
  `LIMIT 0` or `LIMIT 1`.

  A naive default implementation of this method lives in [[metabase.query-processor.metadata]] that runs the query in
  question with a `LIMIT 1` added to it. Drivers that can infer result metadata in a more performant way (i.e.,
  without actually running the query) should implement this method.

  The `:sql-jdbc` parent driver provides a default implementation for JDBC-based drivers
  in [[metabase.driver.sql-jdbc.metadata/query-result-metadata]], so you shouldn't need to implement this yourself if
  your driver derives from `:sql-jdbc`. For other drivers, please use this implementation as a reference when working
  on your own one.

  There is no guarantee that `query` is already fully compiled from MBQL to the appropriate native query
  language (e.g. SQL), so you should call [[metabase.query-processor.compile/compile]] to get a fully-compiled native
  query."
  {:added "0.51.0", :arglists '([driver query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(def features
  "Set of all features a driver can support."
  #{;; Does this database track and enforce primary key and foreign key constraints in the schema?
    ;; Is the database capable of reporting columns as PK or FK? (Relevant during sync.)
    ;;
    ;; Not to be confused with Metabase's notion of foreign key columns. Those are user definable and power eg.
    ;; implicit joins.
    :metadata/key-constraints
    ;;
    ;; Does this database support nested fields for any and every field except primary key (e.g. Mongo)?
    :nested-fields
    ;;
    ;; Does this database support nested fields but only for certain field types (e.g. Postgres and JSON / JSONB columns)?
    :nested-field-columns
    ;;
    ;; Does this driver support setting a timezone for the query?
    :set-timezone
    ;;
    ;; Does the driver support *basic* aggregations like `:count` and `:sum`? (Currently, everything besides standard
    ;; deviation is considered \"basic\"; only GA doesn't support this).
    ;;
    ;; DEFAULTS TO TRUE.
    :basic-aggregations
    ;;
    ;; Does this driver support standard deviation and variance aggregations? Note that if variance is not supported
    ;; directly, you can calculate it manually by taking the square of the standard deviation. See the MongoDB driver
    ;; for example.
    :standard-deviation-aggregations
    ;;
    ;; Does this driver support expressions (e.g. adding the values of 2 columns together)?
    :expressions
    ;;
    ;; Does this driver support parameter substitution in native queries, where parameter expressions are replaced
    ;; with a single value? e.g.
    ;;
    ;;    SELECT * FROM table WHERE field = {{param}}
    ;;    ->
    ;;    SELECT * FROM table WHERE field = 1
    :native-parameters
    ;;
    ;; Does the driver support using expressions inside aggregations? e.g. something like \"sum(x) + count(y)\" or
    ;; \"avg(x + y)\"
    :expression-aggregations
    ;;
    ;; Does the driver support expressions consisting of a single literal value like `1`, `\"hello\"`, and `false`.
    :expression-literals
    ;;
    ;; Does the driver support using a query as the `:source-query` of another MBQL query? Examples are CTEs or
    ;; subselects in SQL queries.
    :nested-queries
    ;;
    ;; Does this driver support native template tag parameters of type `:card`, e.g. in a native query like
    ;;
    ;;    SELECT * FROM {{card}}
    ;;
    ;; do we support substituting `{{card}}` with another compiled (nested) query?
    ;;
    ;; By default, this is true for drivers that support `:native-parameters` and `:nested-queries`, but drivers can opt
    ;; out if they do not support Card ID template tag parameters.
    :native-parameter-card-reference
    ;;
    ;; Does the driver support persisting models
    :persist-models
    ;; Is persisting enabled?
    :persist-models-enabled
    ;;
    ;; Does the driver support binning as specified by the `binning-strategy` clause?
    :binning
    ;;
    ;; Does this driver not let you specify whether or not our string search filter clauses (`:contains`,
    ;; `:starts-with`, and `:ends-with`, collectively the equivalent of SQL `LIKE`) are case-sensitive or not? This
    ;; informs whether we should present you with the 'Case Sensitive' checkbox in the UI. At the time of this writing
    ;; SQLite, SQLServer, and MySQL do not support this -- `LIKE` clauses are always case-insensitive.
    ;;
    ;; DEFAULTS TO TRUE.
    :case-sensitivity-string-filter-options
    ;;
    ;; Implicit joins require :left-join (only) to work.
    :left-join
    :right-join
    :inner-join
    :full-join
    ;;
    :regex
    ;;
    ;; Added in 57.x; whether the driver in question supports lookaheads and lookbehinds in regular expressions; by
    ;; default this is true if the driver supports `:regex` but can be disabled for drivers where this is not true,
    ;; like BigQuery.
    :regex/lookaheads-and-lookbehinds
    ;;
    ;; Does the driver support advanced math expressions such as log, power, ...
    :advanced-math-expressions
    ;;
    ;; Does the driver support percentile calculations (including median)
    :percentile-aggregations
    ;;
    ;; Does the driver support discrete percentiles, i.e. `:percentile` and `:median` clauses with the option
    ;; `:percentile-type :discrete`, which return an actual value from the column instead of interpolating?
    ;; Requires `:percentile-aggregations`.
    :percentile-aggregations/discrete
    ;;
    ;; Does the driver support date extraction functions? (i.e get year component of a datetime column)
    ;; DEFAULTS TO TRUE
    :temporal-extract
    ;;
    ;; Does the driver support doing math with datetime? (i.e Adding 1 year to a datetime column)
    ;; DEFAULTS TO TRUE
    :date-arithmetics
    ;;
    ;; Does the driver support the :now function
    :now
    ;;
    ;; Does the driver support converting timezone?
    ;; DEFAULTS TO FALSE
    :convert-timezone
    ;;
    ;; Does the driver support :datetime-diff functions
    :datetime-diff
    ;;
    ;; Does the driver support experimental "writeback" actions like "delete this row" or "insert a new row" from 44+?
    :actions
    ;;
    ;; Does the driver support storing table privileges in the application database for the current user?
    :table-privileges
    ;;
    ;; Does the driver support uploading files
    :uploads
    ;;
    ;; Does the driver support schemas (aka namespaces) for tables
    ;; DEFAULTS TO TRUE
    :schemas
    ;;
    ;; Does the driver support multi-level-schema for e.g. multicatalog support in databricks
    :multi-level-schema
    ;;
    ;; Does the driver support table renaming
    :rename
    ;;
    ;; Does the driver support atomic multi-table renaming
    :atomic-renames
    ;;
    ;; Test-only acknowledgements of how a Python transform replaces an existing target on this driver. Without
    ;; `:atomic-renames`, the replacement isn't atomic, and a test fails unless the driver's test extensions support
    ;; exactly the one of these that matches.
    ;;
    ;; With `:rename` but not `:atomic-renames`: the transform loads a new table, drops the target, then renames the
    ;; new table into place. Between the drop and the rename, readers find no table.
    :test/python-transforms-without-atomic-renames
    ;;
    ;; With neither: the transform drops the target, then creates and fills it again. Readers find the table missing,
    ;; then partly filled, and a failed run loses the old data.
    :test/python-transforms-without-renames
    ;;
    ;; Does the driver support CREATE OR REPLACE TABLE syntax
    :create-or-replace-table
    ;;
    ;; Does the driver support custom writeback actions. Drivers that support this must
    ;; implement [[execute-write-query!]]
    :actions/custom
    ;;
    ;; Does the driver support editing data within database tables.
    :actions/data-editing
    ;;
    ;; Can a single row action (`:model.row/*`, `:table.row/*`) act on several rows at once? Drivers that support this
    ;; should make the whole batch atomic.
    :actions/bulk
    ;;
    ;; Does changing the JVM timezone allow producing correct results? (See #27876 for details.)
    :test/jvm-timezone-setting
    ;;
    ;; Does the driver support connection impersonation (i.e. overriding the role used for individual queries)?
    :connection-impersonation
    ;;
    ;; Does the driver require specifying the default connection role for connection impersonation to work?
    :connection-impersonation-requires-role
    ;;
    ;; Does the driver require specifying a collection (table) for native queries? (mongo)
    :native-requires-specified-collection
    ;;
    ;; Index sync is turned off across the application as it is not used ATM.
    ;; Does the driver support column(s) support storing index info
    :index-info
    ;;
    ;; Does the driver support a faster `sync-fields` step by fetching all FK metadata in a single collection?
    ;; if so, `metabase.driver/describe-fields` must be implemented instead of `metabase.driver/describe-table`
    :describe-fields
    ;;
    ;; Does the driver support a faster `sync-indexes` step by fetching all index metadata in a single collection?
    ;; If true, `metabase.driver/describe-indexes` must be implemented instead of `metabase.driver/describe-table-indexes`
    :describe-indexes
    ;;
    ;; Does the driver support automatically adding a primary key column to a table for uploads?
    ;; If so, Metabase will add an auto-incrementing primary key column called `_mb_row_id` for any table created or
    ;; updated with CSV uploads, and ignore any `_mb_row_id` column in the CSV file.
    ;; DEFAULTS TO TRUE
    :upload-with-auto-pk
    ;;
    ;; Does the driver support fingerprint the fields. Default is true
    :fingerprint
    ;;
    ;; Does a connection to this driver correspond to a single database (false), or to multiple databases (true)?
    ;; Default is false; ie. a single database. This is common for classic relational DBs and some cloud databases.
    ;; Some have access to many databases from one connection; eg. Athena connects to an S3 bucket which might have
    ;; many databases in it.
    :connection/multiple-databases
    ;;
    ;; Does the driver support identifiers for tables and columns that contain spaces. Defaults to `false`.
    :identifiers-with-spaces
    ;;
    ;; Does this driver support UUID type
    :uuid-type
    ;;
    ;; Does this driver support splitting strings and extracting a part?
    :split-part
    ;;
    ;; Does this driver support collation settings on text fields?
    :collate
    ;;
    ;; True if this driver requires `:temporal-unit :default` on all temporal field refs, even if no temporal
    ;; bucketing was specified in the query.
    ;; Generally false, but a few time-series based analytics databases (eg. Druid) require it.
    :temporal/requires-default-unit
    ;;
    ;; Does this driver support window functions like cumulative count and cumulative sum? (default: false)
    :window-functions/cumulative
    ;;
    ;; Does this driver support the new `:offset` MBQL clause added in 50? (i.e. SQL `lag` and `lead` or equivalent
    ;; functions)
    :window-functions/offset
    ;;
    ;; Does this driver support parameterized sql, eg. in prepared statements?
    :parameterized-sql
    ;;
    ;; Does this driver support the :distinct-where function?
    :distinct-where
    ;;
    ;; Does this driver support sandboxing with saved questions?
    :saved-question-sandboxing
    ;;
    ;; Does this driver support casting text and floats to integers? (`integer()` custom expression function)
    :expressions/integer
    ;;
    ;; Does this driver support casting values to text? (`text()` custom expression function)
    :expressions/text
    ;;
    ;; Does this driver support casting text to dates? (`date()` custom expression function)
    :expressions/date
    ;;
    ;; Does this driver support casting text to datetimes?? (`datetime()` custom expression function)
    :expressions/datetime
    ;;
    ;; Does this driver support casting text to floats? (`float()` custom expression function)
    :expressions/float
    ;;
    ;; Does this driver support returning the current date? (`today()` custom expression function)
    :expressions/today
    ;;
    ;; Does this driver support "temporal-unit" template tags in native queries?
    :native-temporal-units
    ;;
    ;; Does this driver support creating tables on their own without adding data?
    :test/create-table-without-data
    ;;
    ;; Does this driver support transforms with a table as the target?
    :transforms/table
    ;;
    ;; Does this driver support executing python transforms?
    :transforms/python
    ;;
    ;; Does this driver support running transform test suites against temp tables? Drivers with this feature
    ;; implement [[temp-table-name]], [[compile-create-temp-table]], [[compile-drop-temp-table]],
    ;; [[do-with-test-connection]], [[execute-on-connection!]] and [[query-on-connection]].
    :transforms/testing
    ;;
    ;; Does this driver support creating an index (in the broad sense -- see the comment above
    ;; [[supported-index-methods]]) as a standalone statement after the transform target table already exists?
    ;; Drivers with this feature implement [[supported-index-methods]] and [[compile-create-index]]. Contrast with
    ;; drivers that inline indexes into the table-creation statement itself (e.g. Redshift sortkeys).
    :index/standalone-create
    ;;
    ;; Does this driver inline an index into the table-creation statement itself (e.g. Redshift SORTKEY, BigQuery
    ;; CLUSTER BY) rather than creating it afterwards? Drivers with this feature implement [[supported-index-methods]]
    ;; and render the index in [[compile-transform]] (the CTAS for a SQL transform) and/or [[create-table!]] (the
    ;; CREATE TABLE for a Python transform).
    :index/inline-create
    ;;
    ;; Does this driver support reading the indexes that physically exist on a table? Drivers with this feature
    ;; implement [[fetch-table-indexes]].
    :index/fetch
    ;;
    ;; Does this driver support calculating dependencies of native queries?
    :dependencies/native
    ;;
    ;; Does this driver properly support the table-exists? method for checking table existence?
    :metadata/table-existence-check
    ;;
    ;; Whether the driver supports loading dynamic test datasets on each test run. Eg. datasets with names like
    ;; `checkins:4-per-minute` are created dynamically in each test run. This should be truthy for every driver we test
    ;; against except for Athena and Databricks which currently require test data to be loaded separately.
    :test/dynamic-dataset-loading
    ;;
    ;; Some DBs allow you to connect to a DB that doesn't exist by creating it for you.
    ;; This is to allow such DBs to opt out of tests that rely on not being able to connect to non-existent DBs.
    :test/creates-db-on-connect
    ;;
    ;; For some cloud DBs the test database is never created, and can't or shouldn't be destroyed.
    ;; This is to allow avoiding destroying the test DBs of such cloud DBs.
    :test/cannot-destroy-db
    ;;
    ;; There are drivers that support uuids in queries, but not in create table as eg. Athena.
    :test/uuids-in-create-table-statements
    ;;
    ;; Use fake sync for slow drivers (e.g., Redshift). When enabled, the test infrastructure directly inserts
    ;; Table/Field rows from the dbdef instead of calling sync-database!, which can take ~10 minutes for Redshift.
    ;; Generally should be enabled for any driver where sync-database! takes longer than a few seconds.
    :test/use-fake-sync
    ;;
    ;; Does this driver support Metabase's database routing feature?
    :database-routing
    ;;
    ;; Does this driver support replication?
    :database-replication
    ;;
    ;; whether this driver supports checking table writeable permissions
    :metadata/table-writable-check
    ;;
    ;; Does `describe-database` give each table an `:estimated_row_count` from the database's catalog? Sync keeps a
    ;; stored estimate when a table comes without the key only for a driver that declares this; for any other driver,
    ;; a table without the key clears it. Sync may ask without a database, so the answer must not depend on one.
    :metadata/table-row-count-estimates
    ;;
    ;; Does this driver support creating a java.sql.Statement via a Connection?
    :jdbc/statements
    ;;
    ;; Can `Statement.setQueryTimeout` be called safely on this driver's statements? Defaults to true; set to
    ;; false for drivers where calling it poisons the underlying session (e.g. SparkSQL, where the call closes the
    ;; Thrift transport on the server side, causing subsequent statement close() to throw).
    :jdbc/set-query-timeout
    ;;
    ;; May [[query-on-connection]] cap a query's rows with `Statement.setMaxRows`? Defaults to true. False for Redshift:
    ;; in a data-test run there, a capped query left the transaction aborted, and the next statement failed with "current
    ;; transaction is aborted". What triggers it is unknown; the same sequence passes in other tests. Without the flag,
    ;; [[query-on-connection]] streams the result and stops reading at the cap. Only [[query-on-connection]] consults it.
    :jdbc/set-max-rows
    ;;
    ;; Does this driver provide :database-default on (describe-fields) or (describe-table)
    :describe-default-expr
    ;;
    ;; Does this driver provide :database-is-nullable on (describe-fields) or (describe-table)
    :describe-is-nullable
    ;;
    ;; Does this driver provide :database-is-generated on (describe-fields) or (describe-table)
    :describe-is-generated
    ;;
    ;; Does this driver support the workspace feature
    :workspace
    ;;
    ;; Does this driver support table references in native queries -- for example, "select * from {{table}}" where
    ;; `{{table}}` gets replaced by a reference to a table.
    :parameters/table-reference
    ;;
    ;; Does this driver have a native single-scan pivot compiler — one that runs the shared upstream
    ;; (filters/joins/expressions) once and emits every breakout combination in a single query, rather
    ;; than a query per combination? Drivers that opt in must supply a `:pivot` clause compiler that
    ;; emits the `pivot-grouping` column alongside the breakouts and aggregations.
    :native-pivot-tables
    ;;
    ;; Does this driver support compiling multi-stage queries to CTEs instead of nested subselects?
    ;; The driver should support putting a CTE at the start of a statement, or after `CREATE TABLE`
    ;; or `INSERT INTO`, or the driver should change these statements so they are valid
    ;; (e.g. `driver/compile-insert :sqlserver`). Queries with a native stage that has its own CTE, and cards that a
    ;; native query references with `{{#123}}`, always compile with nested subselects.
    :stage-ctes
    ;;
    ;; Should an aggregation with no breakouts over a previous stage go in its own stage CTE? This is for databases
    ;; like Postgres that do not use an index for MIN/MAX when the aggregation is in a SELECT that has a WITH clause.
    ;; Only applies to queries compiled with `:stage-ctes`.
    :stage-ctes/nest-single-row-aggregation
    ;;
    ;; Does this driver read a better sample than the first rows with [[table-random-sample]]? The sample uses the
    ;; engine's own sampling syntax, so a driver declares it for itself only, as `(= driver :my-driver)`, and a child
    ;; driver keeps its own [[table-rows-sample]] unless it declares the feature too.
    :table-random-sample
    ;;
    ;; Does this driver give statistics of a table from its database's catalog with [[table-statistics]]: its row
    ;; count, the values of its fields, and their distinct count and nil fraction? The statistics depend on the
    ;; engine's catalog, so a driver declares it for itself only, as `(= driver :my-driver)`, and a child driver does
    ;; not inherit it.
    :table-statistics
    ;;
    ;; Added in 66; this can be removed in 69 when we make this the default and only supported option.
    ;;
    ;; Does this driver supporting executing native queries in the MBQL 5 shape directly, as opposed to the legacy
    ;; MBQL shape? Default `false` This only affects the shape of arguments passed to
    ;; [[execute-reducible-query]]. See driver changelog for more notes on the differences between the shapes.
    ;;
    :mbql-5-native-query-execution})

(mr/def ::feature
  "Valid driver feature keyword: one of [[features]], or a namespace-qualified keyword, which [[database-supports?]]
  accepts without it being listed there (allowed since tests define them for various purposes)."
  [:or
   (into [:enum {:error/message "valid driver feature"}] (sort features))
   qualified-keyword?])

(defmulti database-supports?
  "Does this driver and specific instance of a database support a certain `feature`?
  (A feature is a keyword, and can be any of the ones listed above in `driver-features`.
  Note that it's the same set of `driver-features` with respect to
  both database-supports? and [[supports?]])

  Database is guaranteed to be a `:metabase.lib.schema.metadata/database` instance.

  Most drivers can always return true or always return false for a given feature
  (e.g., :left-join is not supported by any version of Mongo DB).

  In some cases, a feature may only be supported by certain versions of the database engine.
  In this case, after implementing `[[dbms-version]]` for your driver
  you can determine whether a feature is supported for this particular database.

    (database-supports? :mongo :set-timezone mongo-db) ; -> true"
  {:arglists '([driver feature database]), :added "0.41.0"}
  (fn [driver feature _database]
    ;; only make sure unqualified keywords are explicitly defined in [[features]].
    (when (simple-keyword? feature)
      (when-not (features feature)
        (throw (ex-info (tru "Invalid driver feature: {0}" feature)
                        {:feature feature}))))
    [(dispatch-on-initialized-driver driver) feature])
  :hierarchy #'hierarchy)

(mu/defmethod database-supports? :default
  [_driver   :- :keyword
   _feature  :- ::feature
   _database :- [:maybe :map]]
  false)

(doseq [[feature supported?] {:convert-timezone                       false
                              :basic-aggregations                     true
                              :case-sensitivity-string-filter-options true
                              :date-arithmetics                       true
                              :parameterized-sql                      false
                              :temporal-extract                       true
                              :schemas                                true
                              :test/jvm-timezone-setting              true
                              :fingerprint                            true
                              :upload-with-auto-pk                    true
                              :saved-question-sandboxing              true
                              :test/create-table-without-data         true
                              :test/dynamic-dataset-loading           true
                              :test/uuids-in-create-table-statements  true
                              :test/use-fake-sync                     false
                              :metadata/table-existence-check         false
                              :metadata/table-writable-check          false
                              :workspace                              false}]
  (defmethod database-supports? [::driver feature] [_driver _feature _db] supported?))

;;; By default a driver supports `:native-parameter-card-reference` if it supports `:native-parameters` AND
;;; `:nested-queries`.
(defmethod database-supports? [::driver :native-parameter-card-reference]
  [driver _feature database]
  (and (database-supports? driver :native-parameters database)
       (database-supports? driver :nested-queries database)))

;; by default a driver supports `:regex/lookaheads-and-lookbehinds` if it also supports `:regex` and vice versa
(defmethod database-supports? [::driver :regex/lookaheads-and-lookbehinds]
  [driver _feature database]
  (database-supports? driver :regex database))

(defmulti ^String escape-alias
  "Escape a `column-or-table-alias` string in a way that makes it valid for your database. This method is used for
  existing columns; aggregate functions and other expressions; joined tables; and joined subqueries; be sure to return
  the lowest common denominator amongst if your database has different requirements for different identifier types.

  These aliases can be dynamically generated in [[metabase.query-processor.util.add-alias-info]] or elsewhere
  (usually based on underlying table or column names) but can also be specified in the MBQL query itself for explicit
  joins. For `:sql` drivers, the aliases generated here will be quoted in the resulting SQL.

  The default impl of [[escape-alias]] calls [[metabase.driver.impl/truncate-alias]] and truncates the alias
  to [[metabase.driver.impl/default-alias-max-length-bytes]]. You can call this function with a different max length
  if you need to generate shorter aliases.

  That method is currently only used drivers that derive from `:sql` and for drivers that support joins. If your
  driver is/does neither, you do not need to implement this method at this time."
  {:added "0.42.0", :arglists '([driver column-or-table-alias])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(mu/defmethod escape-alias ::driver :- :string
  [_driver alias-name :- :string]
  (driver.impl/truncate-alias alias-name))

(defmulti humanize-connection-error-message
  "Return a humanized (user-facing) version of an connection error message.
  Generic error messages provided in [[metabase.driver.util/connection-error-messages]]; should be returned
  as keywords whenever possible. This provides for both unified error messages and categories which let us point
  users to the erroneous input fields.
  Error messages can also be strings, or localized strings, as returned by [[metabase.util.i18n/trs]] and
  [[metabase.util.i18n/tru]].
  Passed a collection of all non-nil exception messages that were thrown during connection attempt."
  {:added "0.32.0" :arglists '([this messages])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod humanize-connection-error-message ::driver [_ messages]
  (first messages))

(defmulti mbql->native
  "Transpile an MBQL query into the appropriate native query form. `query` will match the schema for an MBQL 5 query in
  `:metabase.lib.schema/query`; this function should return a compiled query that matches the
  `:metabase.query-processor.compile/compiled` schema.

  If the underlying query language supports remarks or comments, the driver should
  use [[metabase.query-processor.util/query->remark]] to generate an appropriate message and include that in an
  appropriate place; alternatively a driver might directly include the query's `:info` dictionary if the underlying
  language is JSON-based.

  The result of this function will be passed directly into calls to [[execute-reducible-query]].

  For example, a driver like Postgres would build a valid SQL expression and return a map such as:

    {:query \"-- Metabase card: 10 user: 5
              SELECT * FROM my_table\"}

  In 0.51.0 and above, drivers should look the value of [[*compile-with-inline-parameters*]] and output a query with
  all parameters inline when it is truthy."
  {:added "0.32.0", :arglists '([driver query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti prettify-native-form
  "Pretty-format native form presumably coming from compiled query.
  Used eg. in the API endpoint `/dataset/native`, to present the user with a nicely formatted query.

  # How to use and extend this method?

  At the time of writing, this method acts as identity for nosql drivers. However, story with sql drivers is a bit
  different. To extend it for sql drivers, developers could use [[metabase.driver.sql.util/format-sql]]. Function
  in question is implemented in a way, that developers, implementing this multimethod can:
  - Avoid implementing it completely, if their driver keyword representation corresponds to key in
    [[metabase.driver.sql.util/dialects]] (eg. `:postgres`).
  - Ignore implementing it, if it is sufficient to format their drivers native form with dialect corresponding
    to `:standardsql`'s value from the dialects map (eg `:h2`).
  - Use [[metabase.driver.sql.util/format-sql]] in this method's implementation, providing dialect keyword
    representation that corresponds to to their driver's formatting (eg. `:sqlserver` uses `:tsql`).
  - Completely reimplement this method with their special formatting code."
  {:added "0.47.0", :arglists '([driver native-form])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod prettify-native-form ::driver
  [_ native-form]
  native-form)

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic ^{:added "0.51.0"} *compile-with-inline-parameters*
  "Whether to compile an MBQL query to native with parameters spliced inline (as opposed to using placeholders like `?`
  and passing the parameters separately.) Normally we want to pass parameters separately to protect against SQL
  injection and whatnot, but when converting an MBQL query to SQL it's nicer for people to see

    WHERE bird_type = 'cockatiel'

  instead of

    WHERE bird_type = ?

  so we bind this to `true`.

  Drivers that have some notion of parameterized queries (e.g. `:sql-jdbc`-based drivers) should look at the value of
  this dynamic variable in their implementation of [[metabase.driver/mbql->native]] and adjust query compilation
  behavior accordingly."
  false)

;; TODO -- shouldn't this be called `notify-database-updated!`, since the expectation is that it is done for side
;; effects? issue: https://github.com/metabase/metabase/issues/39367
(defmulti notify-database-updated
  "Notify the driver that the attributes of `database`, the Lib metadata of a Database, have changed, or that it was
  deleted. This is specifically relevant in the event that the driver was doing some caching or connection pooling;
  the driver should release ALL related resources when this is called."
  {:added "0.32.0" :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod notify-database-updated ::driver [_ _]
  nil) ; no-op

(defmulti sync-in-context
  "Drivers may provide this function if they need to do special setup before a sync operation such as
  `sync-database!`. The sync operation itself is encapsulated as the lambda `f`, which must be called with no arguments.

    (defn sync-in-context [driver database f]
      (with-connection [_ database]
        (f)))"
  {:added "0.32.0", :arglists '([driver database f])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod sync-in-context ::driver [_ _ f] (f))

(defmulti table-rows-seq
  "Return a sequence of *all* the rows in a given `table`, which is guaranteed to have at least `:name` and `:schema`
  keys. (It is guaranteed to satisfy the `:metabase.sync.schema/database-metadata-table` schema.) Currently, this
  is only used for iterating over the values in a `_metabase_metadata` table. As such, the results are not expected to
  be returned lazily. There is no expectation that the results be returned in any given order.

  This method is currently only used by the H2 driver to load the Sample Database, so it is not necessary for any other
  drivers to implement it at this time."
  {:added "0.32.0" :arglists '([driver database table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti db-default-timezone
  "Return the *system* timezone ID name of this database, i.e. the timezone that local dates/times/datetimes are
  considered to be in by default. Ideally, this method should return a timezone ID like `America/Los_Angeles`, but an
  offset formatted like `-08:00` is acceptable in cases where the actual ID cannot be provided.

  This is currently used only when syncing the
  Database (see [[metabase.sync.sync-metadata.sync-timezone/sync-timezone!]]) -- the result of this method is stored
  in the `timezone` column of Database.

  *In theory* this method should probably not return `nil`, since every Database presumably assumes some timezone for
  LocalDate(Time)s types, but *in practice* implementations of this method return `nil` for some drivers. For example
  the default implementation for `:sql-jdbc` returns `nil` unless the driver in question
  implements [[metabase.driver.sql-jdbc.sync/db-default-timezone]]; the `:h2` driver does not for example. Why is
  this? Who knows, but it's something you should keep in mind.

  This method should return a [[String]], a [[java.time.ZoneId]], or a [[java.time.ZoneOffset]]."
  {:added "0.34.0", :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod db-default-timezone ::driver
  [_driver _database]
  nil)

(defmulti substitute-native-parameters-in-stage-method
  "Implementation for [[substitute-native-parameters-in-stage]]; avoid calling this directly and
  call [[substitute-native-parameters-in-stage]] instead. Only use this for `defmethod` method implementations."
  {:added "0.62.0" :arglists '([driver query stage-number])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(mu/defn substitute-native-parameters-in-stage  :- ::lib.schema/query
  "For drivers that support `:native-parameters`. Substitute parameters in a normalized native query stage, and return
  the updated query.

    {:lib/type :mbql.query/mbql
     :stages   [{:lib/type      :mbql.stage/native
                :native         \"SELECT count(*) FROM table WHERE id = {{param}}\"
                :template-tags {:param {:name \"param\", :display-name \"Param\", :type :number}}
                :parameters    [{:type   :number
                                 :target [:variable [:template-tag \"param\"]]
                                 :value  2}]}]}
    ->
    {:lib/type :mbql.query/mbql
     :stages   [{:lib/type :mbql.stage/native
                 :native   \"SELECT count(*) FROM table WHERE id = 2\"
                 ...}]}

  Much of the implementation for this method is shared across drivers and lives in the
  `metabase.query-processor.parameters.*` namespaces. See the `:sql` and `:mongo` drivers for sample implementations
  of this method. Driver-agnostic end-to-end native parameter tests live in
  [[metabase.query-processor.parameters-test]] and other namespaces."
  {:added "0.62.0"}
  [driver       :- :keyword
   query        :- ::lib.schema/query
   stage-number :- :int]
  (substitute-native-parameters-in-stage-method driver query stage-number))

(defmulti default-field-order
  "Return how fields should be sorted by default for this database."
  {:added "0.36.0" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod default-field-order ::driver [_] :database)

;; TODO -- this can vary based on session variables or connection options
;; Issue: https://github.com/metabase/metabase/pull/39386
(defmulti db-start-of-week
  "Return the day that is considered to be the start of week by `driver`. Should return a keyword such as `:sunday`."
  {:added "0.37.0" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti incorporate-ssh-tunnel-details
  "A multimethod for driver-specific behavior required to incorporate details for an opened SSH tunnel into the DB
  details. In most cases, this will simply involve updating the :host and :port (to point to the tunnel entry point,
  instead of the backing database server), but some drivers may have more specific behavior.

  WARNING! Implementations of this method may create new SSH tunnels, which need to be cleaned up. DO NOT USE THIS
  METHOD DIRECTLY UNLESS YOU ARE GOING TO BE CLEANING UP ANY CREATED TUNNELS! Instead, you probably want to
  use [[metabase.driver.sql-jdbc.connection.ssh-tunnel/with-ssh-tunnel]]. See #24445 for more information."
  {:added "0.39.0" :arglists '([driver db-details])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmulti incorporate-auth-provider-details
  "A multimethod for driver specific behavior required to incorporate response of an auth-provider into the DB details.
   In most cases this means setting the :password and/or :username based on the auth-provider and its response."
  {:added "0.50.17" :arglists '([driver auth-provider auth-provider-response details])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod incorporate-auth-provider-details :default
  [_driver _auth-provider _auth-provider-response details]
  details)

(defmethod incorporate-auth-provider-details :sql-jdbc
  [_driver auth-provider auth-provider-response details]
  (case auth-provider
    (:oauth :azure-managed-identity)
    (let [{:keys [access_token expires_in]} auth-provider-response]
      (cond-> (assoc details :password access_token)
        expires_in (assoc :password-expiry-timestamp (u/wallclock-ms-in
                                                      (* (- (parse-long expires_in)
                                                            auth-provider/azure-auth-token-renew-slack-seconds)
                                                         1000)))))

    (merge details auth-provider-response)))

;;; TODO:
;;;
;;; 1. We definitely should not be asking drivers to "update the value for `:details`". Drivers shouldn't touch the
;;;    application database.
;;; 2. Something that is done for side effects like updating the application DB NEEDS TO END IN AN EXCLAMATION MARK!
;;; Issue: https://github.com/metabase/metabase/issues/39392
(defmulti normalize-db-details
  "Normalizes db-details for the given driver. This is to handle migrations that are too difficult to perform via
  regular Liquibase queries. This multimethod will be called from a `:post-select` handler within the database model.
  The full `database` model object is passed as the 2nd parameter, and the multimethod implementation is expected to
  update the value for `:details`. The default implementation is essentially `identity` (i.e returns `database`
  unchanged). This multimethod will only be called if `:details` is actually present in the `database` map.

  Implementations should normalize `:details`, `:write-data-details`, and `:admin-details` (each if present),
  since `:write-data-details` and `:admin-details` are merged on top of `:details` by
  [[metabase.driver.connection/effective-details]] under their respective contexts. Un-normalized fields in
  the overlay maps can leak through to the merged result. See [[metabase.driver.connection]] for more
  information."
  {:added "0.41.0" :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod normalize-db-details ::driver
  [_ database]
  ;; no normalization by default
  database)

(defmulti db-details-to-test-and-migrate
  "When `details` are in an ambiguous state, this should return a sequence of modified `details` of the
   possible, normalized, unambiguous states.

   The result of this function will be used to test each new `details`, in order,
   and the first one that succeeds will be saved in the database.

   If none of the details succeed, nothing will change.
   Returning `nil` will skip the test.

   This should, in practice, supersede `normalize-db-details`."
  {:added "0.52.12" :arglists '([driver details])}
  dispatch-on-initialized-driver-safe-keys
  :hierarchy #'hierarchy)

(defmethod db-details-to-test-and-migrate ::driver
  [_ _database]
  ;; nothing by default
  nil)

(defmulti superseded-by
  "Returns the driver that supersedes the given `driver`.  A non-nil return value means that the given `driver` is
  deprecated in Metabase and will eventually be replaced by the returned driver, in some future version (at which point
  any databases using it will be migrated to the new one).

  This is currently only used on the frontend for the purpose of showing/hiding deprecated drivers. A driver can make
  use of this facility by adding a top-level `superseded-by` key to its plugin manifest YAML file, or (less preferred)
  overriding this multimethod directly."
  {:added "0.41.0" :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmethod superseded-by :default
  [_]
  nil)

;;; The row actions -- the implicit actions of models and Data Apps, and table editing -- act on one row at a time
;;; through these three methods. Drivers that support `:actions` implement all three.
;;;
;;; Rows and primary keys are maps of column name to value, using the names of the Table's Fields. `pk` holds a value
;;; for every primary key column of the Table, which Metabase knows from the Fields with `:semantic-type :type/PK`.
;;; Values come as the user entered them: the driver converts them to the column's type. The rows a method returns
;;; also use the Field names.
;;;
;;; Each call changes at most one row, or nothing. A driver whose database has transactions makes each call atomic; a
;;; driver whose database lacks them must check before it writes, and should document that the check can race with
;;; other writers. Errors are `ex-info`s with `:status-code 400`, and the error types in `metabase.actions.error` where
;;; they apply.

(defmulti action-create-row!
  "Insert `row` into the Table with `table-id` of `database`, and return the row as the database stored it.

  `pk-columns` are the names of the Table's primary key columns."
  {:added "0.66.0", :arglists '([driver database {:keys [table-id pk-columns row]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti action-update-row!
  "Set the columns in `row` on the one row of the Table with `table-id` of `database` whose primary key is `pk`, and
  return `{:before row, :after row}`.

  Throw a 400 if no row has that primary key, or if more than one does; in that case nothing may have changed."
  {:added "0.66.0", :arglists '([driver database {:keys [table-id pk row]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti action-delete-row!
  "Delete the one row of the Table with `table-id` of `database` whose primary key is `pk`, and return `{:before row}`.

  Throw a 400 if no row has that primary key, or if more than one does; in that case nothing may have changed."
  {:added "0.66.0", :arglists '([driver database {:keys [table-id pk]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti execute-write-query!
  "Execute a writeback query e.g. one powering a custom `QueryAction` (see [[metabase.actions.models]]).
  Drivers that support `:actions/custom` must implement this method.

  `query` is in MBQL 5 shape (`:metabase.lib.schema/native-only-query`) if the driver supports
  `:mbql-5-native-query-execution` (added in 66), otherwise the query is in Legacy MBQL shape. See docstring
  for [[execute-reducible-query]] for more information."
  {:changelog-test/ignore true, :added "0.44.0", :arglists '([driver query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti compile-transform
  "Compiles the sql for a transform statement (CREATE TABLE AS), given a compiled inner sql query and a destination."
  {:added "0.57.0", :arglists '([driver {:keys [query output-table]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti compile-insert
  "Compiles the sql for an insert statement (INSERT INTO ... SELECT), given a compiled inner sql query and a destination."
  {:added "0.58.0", :arglists '([driver {:keys [query output-table]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti temp-table-name
  "Returns a new unique name for a temp table created while running a transform test suite."
  {:added "0.64.0", :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti compile-create-temp-table
  "Compiles the `[sql params]` statement creating the temp table `table` from the compiled `query`."
  {:added "0.64.0", :arglists '([driver {:keys [table query]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti compile-drop-temp-table
  "Compiles the `[sql params]` statement dropping the temp table `table` if it exists."
  {:added "0.64.0", :arglists '([driver table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti do-with-test-connection
  "Calls `f` with a single connection to `database` that keeps its temp tables between statements and rolls back
  everything it did afterwards."
  {:added "0.64.0", :arglists '([driver database f])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti execute-on-connection!
  "Executes the `[sql params]` statement on a connection from [[do-with-test-connection]]."
  {:added "0.64.0", :arglists '([driver conn query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti query-on-connection
  "`{:rows :columns}` for the `[sql params]` `query` on a connection from [[do-with-test-connection]]:
  at most `max-rows` rows as vectors, and one `{:name :database_type}` per column, in order.

  Names and types are the engine's own, after whatever folding it applies to unquoted identifiers,
  and are reported whether or not any row comes back."
  {:added "0.64.0", :arglists '([driver conn query {:keys [max-rows]}])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti compile-drop-table
  "Compiles the sql for a drop table statement for a given table."
  {:added "0.57.0", :arglists '([driver table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti execute-raw-queries!
  "Executes a series of 'raw' queries.  A raw query is a vector of a sql string and arguments, in the case of sql
  drivers.

  Drivers that support any of the `:transforms/...` features must implement this method."
  {:added "0.57.0", :arglists '([driver conn-spec queries])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(mr/def ::run-transform-result
  "Result map returned by every `run-transform!` implementation. Must carry an integer `:rows-affected` (the row count
  the transform wrote). Open map — implementations may attach extra keys."
  [:map
   [:rows-affected :int]])

(defmulti run-transform!
  "Runs a transform.

  Drivers that support any of the `:transforms/...` features must implement this method for the appropriate transform
  types.

  Implementations must return a map conforming to [[::run-transform-result]] — i.e. containing an integer
  `:rows-affected`. Define them with `mu/defmethod ... :- ::run-transform-result` so the contract is validated."
  {:added "0.57.0",
   :arglists '([driver
                {:keys [transform-type conn-spec query output-table] :as _transform-details}
                {:keys [overwrite?] :as _opts}])}
  (fn [driver transform-details _opts]
    [(dispatch-on-initialized-driver driver) (:transform-type transform-details)])
  :hierarchy #'hierarchy)

(defmulti drop-transform-target!
  "Drops the target of a transform.

  Drivers that support any of the `:transforms/...` features must implement this method for the appropriate transform
  types."
  {:added "0.57.0",
   :arglists '([driver database {:keys [type schema name] :as _transform-details}])}
  (fn [driver _database transform-details]
    [(dispatch-on-initialized-driver driver) (:type transform-details)])
  :hierarchy #'hierarchy)

(defmethod drop-transform-target! [::driver :table-incremental]
  [driver database target]
  ((get-method drop-transform-target! [driver :table]) driver database target))

(mr/def ::native-query-deps.table-dep
  [:map
   {:closed true}
   [:schema {:optional true} :string]
   [:table  [:or
             ;; not really clear how a driver would be able to work out the ID of a Table
             ;; but [[metabase-enterprise.dependencies.native-validation-test/basic-deps-test]] says they can.
             :metabase.lib.schema.id/table
             :string]]])

(mr/def ::native-query-deps.transform-dep
  [:map
   {:closed true}
   [:transform :metabase.lib.schema.id/transform]])

(mr/def ::native-query-deps.unresolved-table-dep
  [:map
   {:closed true}
   [:unresolved-table [:map
                       {:closed true}
                       [:schema {:optional true} :string]
                       [:table :string]]]])

(mr/def ::native-query-deps
  [:set [:or
         ::native-query-deps.table-dep
         ::native-query-deps.transform-dep
         ::native-query-deps.unresolved-table-dep]])

(defmulti native-query-deps
  "Gets the table dependencies of a given sql string (or equivalent).

  Drivers that support any of the `:transforms/...` features must implement this method.

  `query` is a Lib `:metabase.lib.schema/native-only-query`; you can use [[metabase.driver-api.core/raw-native-query]]
  to get the raw native query as needed.

  A table the query names that matches no synced table or transform target can be returned as
  `{:unresolved-table {:schema ... :table ...}}`, which dependency tracking does not record as an upstream.

  The return value should match the `:metabase.driver/native-query-deps` schema."
  {:added "0.57.0" :arglists '([driver query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod native-query-deps :default
  [driver & args]
  (if (database-supports? driver :dependencies/native nil)
    (throw (ex-info "Database that supports :dependencies/native does not provide an implementation of driver/native-query-deps"
                    {:driver driver
                     :args args}))
    #{}))

(defmulti native-result-metadata
  "Gets the result-metadata for a native query using static analysis (i.e., without actually
  going to the database).

  `native-query` is a `:metabase.lib.schema/native-only-query`."
  {:added "0.57.0" :arglists '([driver native-query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti validate-native-query-fields
  "Validates a native query and returns a list of all 'bad' field references.

  `native-query` is a Lib `:metabase.lib.schema/native-only-query`."
  {:added "0.57.0" :arglists '([driver native-query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti schema-exists?
  "Checks if a schema exists in the given database."
  {:added "0.57.0" :arglists '([driver db-id schema])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod schema-exists? :default [_driver _db-id _schema] false)

(defmulti create-schema-if-needed!
  "Creates a schema if it does not already exist.
   Used to create new schemas for transforms."
  {:added "0.57.0" :arglists '([driver conn-spec schema])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod create-schema-if-needed! :default [_driver _conn-spec _schema] nil)

(defmulti connection-spec
  "Get connection details for a given driver and db object"
  {:added "0.57.0", :arglists '([driver db])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti table-rows-sample
  "Processes a sample of rows produced by `driver`, from the `table`'s `fields`
  using the query result processing function `rff`.
  The default implementation defined in [[[metabase.driver.common.table-rows-sample]] runs a
  row sampling MBQL query using the regular query processor to produce the
  sample rows. This is good enough in most cases so this multimethod should not
  be implemented unless really necessary.
  `opts` is a map that may contain additional parameters:
  `:truncation-size`: size to truncate text fields to if the driver supports
  expressions."
  {:arglists '([driver table fields rff opts]), :added "0.46.0"}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(mr/def ::table-random-sample.options
  "The options of [[table-random-sample]]:
  - `:rows`: about how many rows to read.
  - `:row-count`: the row count estimate of the table, or nil.
  - `:truncation-size`: as for [[table-rows-sample]]."
  [:map
   {:closed true}
   [:rows            {:optional true} pos-int?]
   [:row-count       {:optional true} [:maybe :int]]
   [:truncation-size {:optional true} [:maybe pos-int?]]])

(mr/def ::table-random-sample.result
  "A sample, as [[table-random-sample]] returns it."
  [:map
   {:closed true}
   [:method   :keyword]
   [:result   :any]
   [:fraction {:optional true} [:maybe number?]]
   [:runs     {:optional true} [:maybe :int]]])

(defmulti table-random-sample
  "Reduce, with `rff`, a sample of the rows of `fields` of `table` that is better than its first rows, and return a map
  of how the sample was read and what the reduction returned:

    {:method :block | :row | :first-rows | :unspecified, :fraction 0.004, :runs 200, :result <what rff returned>}

  `:method` is an open set: `:block` and `:row` are better samples, `:first-rows` is what a driver reports when it
  falls back for a table, and `:unspecified` is what [[table-rows-sample]] gives. `:fraction` and `:runs` are optional.

  To decline for a table, for example a view, return `{:method :first-rows}` with no `:result`: sync then reads the
  first rows with [[table-rows-sample]], outside the time limit of the better sample.

  `opts` is `::table-random-sample.options`: `:rows`, about how many rows to read; `:row-count`, the row count
  estimate of the table, or nil; and `:truncation-size`, as for [[table-rows-sample]].

  Sync calls this only for a driver that supports `:table-random-sample`. [[table-rows-sample]] stays the fallback: sync uses it for a driver without the feature, and when
  this method throws an Exception that is not a connection failure, returns a value that is not
  `::table-random-sample.result`, or takes too long. An Error, an interrupt and a connection failure are rethrown."
  {:arglists '([driver table fields rff opts]), :added "0.66.0"}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod table-random-sample ::driver
  [driver table fields rff opts]
  {:method :unspecified
   :result (table-rows-sample driver table fields rff (perf/select-keys opts [:truncation-size]))})

(mr/def ::table-statistics.options
  "The options of [[table-statistics]].
  - `:max-cost` is the cost the caller accepts: `:metadata`, catalog reads only, with no read of the table's data; or
    `:scan`, which also allows reads of the table's data. A driver treats a cost it does not know as `:metadata`.
  - `:want` names the parts the caller wants; with none named, it wants all. A driver spends no cost on a part not
    wanted, and may still return it; it ignores a part it does not know.
  - `:values-limit` is the most values a field's `:values` may have; without it, the driver uses 1,000, the most a
    stored value list keeps. A driver gives no `:values` for a field with more."
  [:map
   {:closed true}
   [:max-cost [:enum :metadata :scan]]
   [:want {:optional true} [:set :keyword]]
   [:values-limit {:optional true} ms/PositiveInt]])

(mr/def ::table-statistics.kind
  "How exact a part of an answer of [[table-statistics]] is: `:exact`; `:sampled`, which the database computed from a
  sample of the rows, as Postgres `ANALYZE` does (not a sample that sync read); or `:estimate`."
  [:enum :exact :sampled :estimate])

(defn- instant-string?
  "Whether `s` parses as an instant."
  [s]
  (try
    (java.time.Instant/parse s)
    true
    (catch java.time.format.DateTimeParseException _
      false)))

(mr/def ::table-statistics.collected-at
  "An ISO-8601 instant in UTC, with seconds, such as `2026-11-23T02:10:00Z`."
  [:and
   [:re #"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z$"]
   [:fn instant-string?]])

(mr/def ::table-statistics.origin
  "Where a part of an answer of [[table-statistics]] came from: `:source` `:catalog` or `:query`, its `:kind`, and,
  if the database records it, `:collected-at`, the time the database collected the part."
  [:map
   {:closed true}
   [:source [:enum :catalog :query]]
   [:kind [:ref ::table-statistics.kind]]
   [:collected-at {:optional true} [:maybe [:ref ::table-statistics.collected-at]]]])

(mr/def ::table-statistics.fingerprint
  "The part of a fingerprint that [[table-statistics]] gives: the global distinct count and nil fraction, and nothing
  else."
  [:map
   {:closed true}
   [:global {:optional true} [:ref :metabase.lib.schema.metadata.fingerprint/fingerprint.global]]])

(mr/def ::table-statistics.field
  "The answer of [[table-statistics]] for one field; see `::table-statistics.result`."
  [:map
   {:closed true}
   [:fingerprint {:optional true} [:ref ::table-statistics.fingerprint]]
   [:values {:optional true} [:map
                              {:closed true}
                              [:complete? :boolean]
                              [:declared? {:optional true} :boolean]
                              [:values [:sequential [:ref ::mu/value]]]]]
   [:origin [:ref ::table-statistics.origin]]
   [:parts {:optional true} [:map-of :keyword [:ref ::table-statistics.origin]]]])

(mr/def ::table-statistics.result
  "An answer of [[table-statistics]], with only what the driver knows, so `{}` when it knows nothing.
  `:row-count` is the table's estimated row count and its origin, like the `:estimated_row_count` of the tables of
  [[describe-database]]. `:fields` is by Field id:
  - `:fingerprint`, `{:global {:distinct-count n :nil% f}}` with the keys the database has; no other part of a
    fingerprint is taken. `:distinct-count` counts NULL as a value, as a sample does; a driver whose catalog does not
    count NULL (such as `pg_stats.n_distinct`) adds 1 when the field has NULLs.
  - `:values`, the field's values in the form that a query of the column gives (an integer for an integer column, not
    a string), at most `:values-limit`. `:complete? true` only when no value of the column is missing; a value can
    have no rows, as a label of an enum type. `:declared? true` when they are the values the column can have, from its
    type, not the values the database saw.
  - `:origin`, where the field's parts came from, and `:parts`, by part, for a part with another origin."
  [:map
   {:closed true}
   [:row-count {:optional true} [:map
                                 {:closed true}
                                 [:value [:int {:min 0}]]
                                 [:origin [:ref ::table-statistics.origin]]]]
   [:fields {:optional true}
    [:map-of :metabase.lib.schema.id/field [:ref ::table-statistics.field]]]])

(defmulti table-statistics
  "What the database of `driver` knows about `table` and its `fields`, at a cost no higher than `(:max-cost opts)`; see
  `::table-statistics.options` and `::table-statistics.result`. `database` is Lib metadata; `table` and `fields` are
  Toucan instances, as for [[table-rows-sample]].

  The driver returns the parts it has and omits the rest, and sync fills the gaps from a sample. Of a fingerprint, only
  the global distinct count and nil fraction are taken. Each part states its origin. A driver fills each part from the
  source that is cheapest for its engine, for example `pg_stats` on Postgres. Declared value lists, such as the labels
  of an enum type, come as `:values` with `:complete? true`, which must be the truth, and `:declared? true`. When the
  driver cannot answer, it returns `{}`. When it throws, sync goes on without the answer, unless the throw is an Error
  or an interrupt.

  The default knows nothing and returns `{}`. Sync calls this only for a driver that supports `:table-statistics`."
  {:arglists '([driver database table fields opts]), :added "0.66.0"}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod table-statistics ::driver
  [_driver _database _table _fields _opts]
  {})

(mu/defn table-statistics-wants? :- :boolean
  "Whether `want`, the `:want` of the options of [[table-statistics]], asks for `part`. No part named asks for all."
  [want :- [:maybe [:set :keyword]]
   part :- :keyword]
  (or (empty? want) (contains? want part)))

(mu/defn table-statistics-field-answers :- [:map-of :metabase.lib.schema.id/field [:ref ::table-statistics.field]]
  "The `:fields` of an answer of [[table-statistics]] for `fields`. A field whose column has statistics in
  `column-stats`, by column name, gets the fingerprint that `stats->fingerprint` makes of them, with `origin`. A field
  gets nothing when that fingerprint is nil or its `:global` is empty. A nested JSON field has no column of its own,
  so it gets nothing."
  [fields             :- [:sequential :map]
   column-stats       :- [:map-of :string :map]
   stats->fingerprint :- ifn?
   origin             :- [:ref ::table-statistics.origin]]
  (into {}
        (keep (fn [{:keys [id nfc_path] field-name :name}]
                (when-let [stats (and (empty? nfc_path) (get column-stats field-name))]
                  (let [fingerprint (stats->fingerprint stats)]
                    (when (seq (:global fingerprint))
                      [id {:fingerprint fingerprint :origin origin}])))))
        fields))

;;; TODO (Cam 2026-05-04) -- this is JDBC-specific, should be moved to [[metabase.driver.sql-jdbc]] or one of its
;;; sub-namespaces
(defmulti set-role!
  "Sets the database role used on a connection. Called prior to query execution for drivers that support connection
  impersonation (an EE-only feature)."
  {:added "0.47.0" :arglists '([driver conn role])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                                    Upload                                                      |
;;; +----------------------------------------------------------------------------------------------------------------+

#_{:clj-kondo/ignore [:metabase/discourage-dynamic-vars]}
(def ^:dynamic *insert-chunk-rows*
  "The number of rows to insert at a time when uploading data to a database. This can be bound for testing purposes."
  nil)

(defmulti table-name-length-limit
  "Return the maximum number of bytes allowed in a table name, or `nil` if there is no limit."
  {:changelog-test/ignore true, :added "0.47.0", :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti column-name-length-limit
  "Return the maximum number of bytes allowed in a column name, or `nil` if there is no limit."
  {:changelog-test/ignore true, :added "0.49.19", :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod column-name-length-limit :default [driver]
  ;; For most databases, the same limit is used for all identifier types.
  (table-name-length-limit driver))

(defmulti create-table!
  "Create a table named `table-name`. If the table already exists it will throw an error.
  `args` is an optional map with an optional entry `primary-key`. The `primary-key` value is a vector of column names
  that make up the primary key."
  {:added "0.47.0", :arglists '([driver database-id table-name column-definitions & args])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti drop-index!
  "Drops an index named `index-name` created by [[metabase.driver/create-index!]]. Throws if the index does not exist."
  {:added "0.58.0", :arglists '([driver database-id schema table-name index-name & args])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti create-index!
  "Create a (sorted/btree) index named `index-name`.
  Should be assumed to block until the index is created.
  Throws if the index already exists."
  {:added "0.58.0", :arglists '([driver database-id schema table-name index-name column-names & args])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                          Indexes (Index Manager)                                               |
;;; +----------------------------------------------------------------------------------------------------------------+

;; "Index" is used in the broad sense here: anything that shapes the physical layout of a transform's target table.
;; Postgres/MySQL use real indexes, Snowflake/BigQuery clustering keys, Redshift sort/dist keys.

(mr/def ::index-field
  "One form field describing how to request an index: the same shape as a [[connection-properties]] descriptor, plus a
  `:columns` type for the indexed columns."
  [:map
   ;; key written into the structured request body, e.g. "unique"
   [:name :string]
   ;; deferred-i18n label (or string)
   [:display-name :any]
   ;; deferred-i18n user facing description
   [:description {:optional true} :any]
   [:type [:enum :string :boolean :select :integer :columns]]
   [:required {:optional true} :boolean]
   ;; `:columns` only: whether per-column asc/desc is offered
   [:directions {:optional true} :boolean]
   ;; `:select` only: choices, each `:value` an enum value of the kind's `::index-structured` branch
   [:options {:optional true} [:sequential [:map
                                            [:name :any]
                                            [:value :string]]]]])

(mr/def ::index-method
  "Metadata for one index kind a driver supports."
  [:map
   ;; deferred-i18n label for the index kind, e.g. "B-Tree" (localizable, so drivers own it rather than the FE)
   [:display-name :any]
   ;; deferred-i18n description of when to use this kind
   [:description {:optional true} :any]
   ;; :standalone = created by a separate statement after the table; :inline = part of the CREATE TABLE
   [:lifecycle [:enum :standalone :inline]]
   [:fields [:sequential [:ref ::index-field]]]])

(mr/def ::supported-index-methods
  "Return shape of [[supported-index-methods]]: index-kind -> metadata."
  [:map-of :keyword [:ref ::index-method]])

(defmulti supported-index-methods
  "Return the index methods this driver supports for transform target tables, as a map of `index-kind` -> metadata
  matching `::supported-index-methods`. Defaults to `{}` for drivers with no index support."
  {:added "0.64.0", :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod supported-index-methods :default
  [_driver _database]
  {})

(defmulti compile-create-index
  "Render a `:standalone` index into the DDL statement(s) that create it on the existing `table` in `schema`.
  `structured` is the index description, e.g. `{:kind :btree, :name \"foo_bar\", :columns [{:name \"bar\"}]}`; it may
  also carry `:unique` and `:if-not-exists` booleans. The index's `:name` is rendered verbatim as the physical name.

  Returns a vector of `[sql-string & params]` queries suitable for [[execute-raw-queries!]]."
  {:added "0.64.0", :arglists '([driver schema table structured])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti refresh-table-stats!
  "Refresh the database's table statistics (e.g. `ANALYZE`) for `table` after a transform run materializes it, so
  query planners see fresh stats. Defaults to a no-op."
  {:added "0.63.0", :arglists '([driver database schema table transform-type])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod refresh-table-stats! :default
  [_driver _database _schema _table _transform-type]
  nil)

(mr/def ::table-index
  "One physical index from [[fetch-table-indexes]], normalized into a cross-driver shape."
  [:map
   {:closed true}
   ;; the physical index name, or nil for an unnamed inline key
   [:name              [:maybe :string]]
   ;; cross-driver category: :btree / :skip-index / :order-by / :sortkey
   [:kind              :keyword]
   ;; warehouse-native type/method: btree/gin/... (PG), minmax/set/... (CH skip-index), compound/interleaved
   ;; (Redshift sortkey); nil for a ClickHouse ORDER BY
   [:access-method     [:maybe :string]]
   [:is-unique         :boolean]
   [:is-primary        :boolean]
   [:is-valid          :boolean]
   ;; key columns in index order; an expression column carries its expression text (e.g. "lower(email)"). never nil:
   ;; drivers fall back to the catalog's expression text rather than emit a missing name.
   [:key-columns       [:sequential :string]]
   ;; non-key INCLUDE / covering columns. nil-tolerant unlike :key-columns, since these aren't backfilled.
   [:include-columns   [:sequential [:maybe :string]]]
   ;; the WHERE clause of a partial index, else nil
   [:partial-predicate [:maybe :string]]
   ;; the catalog's own DDL/clause, the most faithful representation
   [:definition        [:maybe :string]]])

(mr/def ::fetch-table-indexes.result
  [:sequential [:ref ::table-index]])

(defmulti fetch-table-indexes
  "Fetch the physical indexes on `table` in `schema` of `database`, one normalized map per catalog index, matching
  `::fetch-table-indexes.result`. Inline sort keys (ClickHouse `ORDER BY`, Redshift `SORTKEY`) have `:name nil`.

  Distinct from the sync-side [[describe-table-indexes]]/[[describe-indexes]], which capture only single-column indexes
  to flag fields as indexed; this returns full physical detail (uniqueness, partial predicate, INCLUDE columns, key
  order, raw DDL)."
  {:added "0.64.0", :arglists '([driver database schema table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod fetch-table-indexes :default
  [driver _database _schema _table]
  (throw (ex-info (format "fetch-table-indexes is not implemented for driver %s" driver)
                  {:driver driver})))

(defmulti humanize-index-error-message
  "Trim `message`, from an exception an index operation raised ([[fetch-table-indexes]] or the DDL from
  [[compile-create-index]]), for display to the user. The default returns it unchanged."
  {:added "0.64.0", :arglists '([driver message])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod humanize-index-error-message :default
  [_driver message]
  message)

(defmulti drop-table!
  "Drop a table named `table-name`. If the table doesn't exist it will not be dropped. `table-name` may be qualified
  by schema e.g.

    schema.table"
  {:added "0.47.0", :arglists '([driver db-id ^String table-name])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti truncate!
  "Delete the current contents of `table-name`.
  If something like a SQL TRUNCATE statement is supported, we use that, but may otherwise fall back to explicitly
  deleting rows, or dropping and recreating the table.
  Depending on the driver, the semantics can vary on whether triggers are fired, AUTO_INCREMENT is reset etc.
  The application assumes that the implementation can be rolled back if inside a transaction."
  {:added "0.50.0", :arglists '([driver db-id table-name])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti rename-tables!*
  "Driver-specific implementation of table renaming. Takes a pre-sorted map of {from-table to-table}.
   The input map has already been topologically sorted by the public rename-tables! function.
   Implementations should perform the actual rename operations atomically as supported by the database.
   NOTE: Do not call this directly - use rename-tables! instead which handles the topological sort."
  {:added "0.57.0", :arglists '([driver db-id sorted-rename-map])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defn rename-tables!
  "Rename multiple tables atomically. Takes a map of {from-table to-table}.
   Performs topological sort to determine correct rename order, then delegates to driver-specific implementation.
   Implementations should use transactions, compound operations, or metadata locks as supported by the database.
   Table names may be qualified by schema e.g. :schema/table"
  {:added "0.57.0"}
  [driver db-id rename-map]
  (let [sorted-rename-map (-> rename-map
                              (update-vals vector)
                              u/topological-sort
                              (update-vals first))]
    (rename-tables!* driver db-id sorted-rename-map)))

(defmulti rename-table!
  "Rename a single table."
  {:added "0.57.0", :arglists '([driver db-id old-table-name new-table-name])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod rename-table! ::driver
  [driver db-id from-table to-table]
  (rename-tables!* driver db-id {from-table to-table}))

(defmulti insert-into!
  "Insert `values` into a table named `table-name`. `values` is a lazy sequence of rows, where each row's order matches
   `column-names`.

  The types in `values` may include:
  - java.lang.String
  - java.lang.Double
  - java.math.BigInteger
  - java.lang.Boolean
  - java.time.LocalDate
  - java.time.LocalDateTime
  - java.time.OffsetDateTime"
  {:added "0.47.0", :arglists '([driver db-id table-name column-names values])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti insert-col->val
  "Parse a value for insertion based on driver, data source type and column definition.

  Takes:
  - driver: The database driver
  - data-source-type: The data source type, see [[insert-from-source!]]
  - column-def: Column definition map with `:type` and optionally `:database-type`/`:nullable?`
  - val: The value to parse. Format is data-source-type specific.

  Drivers should implement this when their insertion mechanism needs values converted to proper types.

  Default implementation returns the value unchanged"
  {:added "0.57.0", :arglists '([driver data-source-type column-def string-val])}
  (fn [driver type _ _] [(dispatch-on-initialized-driver driver) type])
  :hierarchy #'hierarchy)

(defmulti insert-from-source!
  "Inserts data from a data source into an existing table. Table must exist. Blocks until completion.

  `table-definition` is a map with `:name` (may be schema-qualified) and `:columns`
  (vector of maps with `:name` and optional `:type`, `:database-type`). Column order must match data row order.

  `data-source` dispatches on `:type`. Built-in types include `:jsonl-file` (with `:file`) and `:rows`
  (with `:data` as reducible of row vectors). Drivers may implement additional types.

  Implementations may leave partial data on failure, the method makes no rollback guarantees.
  Data visibility to other connections is not guaranteed immediately.

  Default implementation for `jsonl-file` data-source is provided, which delegate to a `:rows`
  data-source. Non-jdbc drivers must at least implement a `:rows` datasource."
  {:added "0.57.0", :arglists '([driver database-id table-definition data-source])}
  (fn [driver _ _ data-source]
    [(dispatch-on-initialized-driver driver) (:type data-source)])
  :hierarchy #'hierarchy)

(defmethod insert-col->val [::driver :jsonl-file] [_driver _ _column-def val]
  val)

(defmethod insert-from-source! [::driver :jsonl-file]
  [driver db-id {:keys [columns] :as table-definition} {:keys [file]}]
  (with-open [rdr (io/reader file)]
    (let [lines     (line-seq rdr)
          data-rows (map (fn [line]
                           (let [m (json/decode line)]
                             (mapv (fn [column]
                                     (let [raw-val (get m (:name column))]
                                       (insert-col->val driver :jsonl-file column raw-val)))
                                   columns)))
                         (filter (comp not empty?) lines))]
      (insert-from-source! driver db-id table-definition {:type :rows :data data-rows}))))

(defmulti add-columns!
  "Add columns given by `column-definitions` to a table named `table-name`. If the table doesn't exist it will throw an error.
  `args` is an optional map with an optional key `primary-key`. The `primary-key` value is a vector of column names
  that make up the primary key. Currently only a single primary key is supported."
  {:added "0.49.0", :arglists '([driver db-id table-name column-definitions & args])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti alter-columns!
  "Alter columns given by `column-definitions` to a table named `table-name`. If the table doesn't exist it will throw an error.
  Currently, we do not currently support changing the primary key, or take any guidance on how to coerce values."
  {:added "0.49.0"
   :arglists '([driver db-id table-name column-definitions])
   :deprecated "0.54.0"}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti alter-table-columns!
  "Alter columns given by `column-definitions` to a table named `table-name`. If the table doesn't exist it will throw an error.
  Currently, we do not currently support changing the primary key.

  Used to change the types of columns when appending to or replacing uploads with a new .csv that infers a different type.

  `column-definitions` should be supplied as a map of column-name keyword to column type.
  e.g. `{:my-column [:varchar 255]}`

  Note: column types may be supplied as honeysql vectors (e.g. `[:varchar 255]`) or a raw string.
  Both should be handled by implementations.

  Options:

  - `:old-types`: a map of the existing column definitions, e.g `{:my-column [:bigint]}`
     Can be useful to infer an expression to convert old values to the new type
     where the database engine does not support it natively.
     Implementations are free to ignore this parameter if they cannot do anything with it.

  Replaces `alter-columns!` that was previously used for the same purpose in versions < `0.54.0`"
  {:added "0.54.0", :arglists '([driver db-id table-name column-definitions & opts])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

;; used for compatibility with drivers only implementing alter-columns!
;; remove once alter-columns! is deleted (v0.57+)
#_{:clj-kondo/ignore [:deprecated-var]}
(defmethod alter-table-columns! ::driver
  [driver db-id table-name column-definitions & _opts]
  (alter-columns! driver db-id table-name column-definitions))

(defmulti syncable-schemas
  "Returns the set of syncable schemas in the database (as strings)."
  {:added "0.47.0", :arglists '([driver database])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod syncable-schemas ::driver [_ _] #{})

(defmulti upload-type->database-type
  "Returns the database type for a given `metabase.upload` type as a HoneySQL spec. This will be a vector, which allows
  for additional options. Sample values:

  - [:bigint]
  - [[:varchar 255]]
  - [:generated-always :as :identity]"
  {:changelog-test/ignore true, :added "0.47.0", :arglists '([driver upload-type])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti type->database-type
  "Returns the database type for a given Metabase type as a HoneySQL spec."
  {:added "0.57.0", :arglists '([driver base-type])}
  (fn [driver _base-type] driver)
  :hierarchy #'hierarchy)

(defmulti allowed-promotions
  "Returns a mapping of which types a column can be implicitly relaxed to, based on the content of appended values.
  In the context of uploads, this permits certain appends or replacements of an existing csv table
  to change column types with `alter-table-columns!`.

  e.g. `{:metabase.upload/int #{:metabase.upload/float}}` would allow int columns to be migrated to floats.
  If we require a relaxation which is not allowed here, we will reject the corresponding file.

  It is expected that the returned map is transitively closed.
  If type A can be relaxed to B, and B can be relaxed to C, then A must also explicitly list C as a valid relaxation.
  This is to avoid situations where promotions are reachable but require additional user effort,
  such as filtering and re-uploading csv files.

  e.g.

  Valid (transitively closed):
  {:metabase.upload/int #{:metabase.upload/float}
   :metabase.upload/boolean #{:metabase.upload/int, :metabase.upload/float}}
  Since boolean -> int and int -> float, we also include boolean -> float.

  Invalid (not transitively closed):
  {:metabase.upload/int #{:metabase.upload/float}
   :metabase.upload/boolean #{:metabase.upload/int}}
  This would reject a boolean -> float transition, despite boolean reaching float through int."
  {:added "0.54.0", :arglists '([driver])}
  dispatch-on-uninitialized-driver
  :hierarchy #'hierarchy)

(defmethod allowed-promotions ::driver [_]
  ;; for compatibility with older drivers, in which this promotion was assumed
  {:metabase.upload/int #{:metabase.upload/float}})

(defmulti create-auto-pk-with-append-csv?
  "Returns true if the driver should create an auto-incrementing primary key column when appending CSV data to an existing
  upload table. This is because we want to add auto-pk columns for drivers that supported uploads before auto-pk columns
  were introduced by metabase#36249. It should return false if the driver supported the uploads feature in version 48 or later."
  {:added "0.49.0" :arglists '([driver])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod create-auto-pk-with-append-csv? ::driver [_] false)

(defmulti current-user-table-privileges
  "Returns the rows of data as arrays needed to populate the table_privileges table
   with the DB connection's current user privileges.
   The data contains the privileges that the user has on the given `database`.
   The privileges include select, insert, update, and delete.

   The rows have the following keys and value types:
     - role            :- [:maybe :string]
     - schema          :- [:maybe :string]
     - table           :- :string
     - select          :- :boolean
     - update          :- :boolean
     - insert          :- :boolean
     - delete          :- :boolean

   Either:
   (1) role is null, corresponding to the privileges of the DB connection's current user
   (2) role is not null, corresponding to the privileges of the role

   An implementation may honor the option `:timeout-seconds`, the longest that each statement it sends may run; the
   Postgres, SQL Server and Oracle implementations do."
  {:added "0.48.0", :arglists '([driver database & args])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti dynamic-database-types-lookup
  "Generate mapping of `database-types` to base types for dynamic database types (eg. defined by user; postgres enums).

  The `sql-jdbc.sync/database-type->base-type` is used as simple look-up, while this method is expected to do database
  calls when necessary. At the time it was added, its purpose was to check for postgres enum types. Its meant to
  be extended also for other dynamic types when necessary."
  {:added "0.53.0" :arglists '([driver database database-types])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod dynamic-database-types-lookup ::driver
  [_driver _database _database-types]
  nil)

(defmulti adjust-schema-qualification
  "Adjust the given schema to either add or remove further schema qualification.

   In general, the database detail property `multi-level-schema` ought to drive whether a schema gets qualified or not.
   If it is true, schemas should be fully qualified to `catalog` or other addressable hierarchical concept. If false, they should not be.

   Returns a string either of the unchanged `schema` or the adjusted value."
  {:added "0.55.0" :arglists '([driver database schema])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti query-canceled?
  "Test if an exception is due to a query being canceled due to user action. For JDBC drivers this can
  happen when setting `.setQueryTimeout`."
  {:added "0.53.12" :arglists '([driver ^Throwable e])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod query-canceled? ::driver [_ _] false)

(defmulti table-known-to-not-exist?
  "Test if an exception is due to a table not existing."
  {:added "0.54.10" :arglists '([driver ^Throwable e])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod table-known-to-not-exist? ::driver [_ _] false)

(defmulti table-exists?
  "Check if a table exists in the database. Returns true if the table exists, false otherwise.

   If you need proactively to check for table existence, this is the preferred method.
   The default implementation uses describe-table and catches exceptions, but drivers can override
   this with more efficient implementations for databases that support them.."
  {:added "0.57.0" :arglists '([driver database table])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod table-exists? ::driver
  [driver database table]
  (try
    (let [table-info (describe-table driver database table)]
      ;; Some drivers (e.g., BigQuery) return nil for non-existent tables. Others return a map with fields.
      (boolean (seq (:fields table-info))))
    (catch Exception e
      ;; If an exception was thrown, check if it's because the table doesn't exist
      (if (table-known-to-not-exist? driver e)
        false
        (throw e)))))

;;; +----------------------------------------------------------------------------------------------------------------+
;;; |                                           Workspace Isolation                                                  |
;;; +----------------------------------------------------------------------------------------------------------------+

(defmulti workspace-isolation-details
  "Compute the isolation resource descriptors for `workspace` without touching the
   warehouse. Returns a map with:

   - :schema           - The name of the isolated schema/database to create
   - :database_details - Connection details (user, password, etc.) for the isolated user

   Names are deterministic (workspace id + instance slug), but generated credentials
   are random per call — callers must compute this once, merge it into the workspace
   map they pass to [[init-workspace-isolation!]]/[[grant-workspace-read-access!]]/
   [[destroy-workspace-isolation!]], and persist `:database_details` themselves.
   Computing details before init is what makes cleanup of a partially-failed init
   possible: destroy can run with the same map even when init never returned.

   Implementations must be pure computation — no warehouse connections or mutations.
   Reading the database's connection details (e.g. for a bound catalog) is fine;
   callers bind [[metabase.driver.connection/with-admin-connection]] so those resolve
   against the `:admin-details` overlay when configured."
  {:added "0.64.0" :arglists '([driver database workspace])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti init-workspace-isolation!
  "Initialize database isolation for a workspace. Creates an isolated schema/database,
   user credentials, and grants appropriate permissions for the workspace to operate
   within its own namespace.

   `workspace` must already carry `:schema` and `:database_details` — the output of
   [[workspace-isolation-details]] merged over the workspace map. Implementations
   create resources with exactly those identifiers/credentials and must not generate
   names or passwords themselves.

   Implementations should:
   - Create the `:schema` isolated schema or database for the workspace
   - Create the `:database_details` user, with credentials that can only access that schema
   - Grant appropriate permissions (CREATE, INSERT, SELECT, etc.) on the isolated schema

   The return value is unspecified; callers should persist the precomputed details,
   not anything returned from here.

   An implementation may throw `ex-info` with `:workspace/cleanup? false` in its data
   when the failed init left nothing behind, or when it refused a user that was
   already there, which may belong to another parent. The caller must not run
   [[destroy-workspace-isolation!]] for this workspace after that error. The
   `:status-code` in the error is the driver's.

   This is an enterprise feature. Drivers must also return true for
   (database-supports? driver :workspace database) to indicate support.

   Callers are expected to bind [[metabase.driver.connection/with-admin-connection]]
   around this call so connections resolve against the database's `:admin-details`
   overlay when configured. The default `dispatching-provisioner` in
   `metabase-enterprise.workspaces.provisioning` does this; do not rely on
   default connection details from inside impls."
  {:added "0.59.0" :arglists '([driver database workspace])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti destroy-workspace-isolation!
  "Destroy all database resources created for workspace isolation.
   This includes dropping schemas/databases, users, roles, and any other
   resources created by init-workspace-isolation!.

   `workspace` carries `:schema` and `:database_details` — either the persisted
   values from provisioning, or freshly computed via [[workspace-isolation-details]]
   when nothing was persisted (crashed init). Implementations read identifiers from
   the map rather than recomputing them, and must not rely on `:password` matching
   what's on the warehouse (a recomputed password never does).

   Should be called when deleting a workspace. Implementations should be
   idempotent - calling on an already-destroyed workspace should not error.

   Same admin-connection-scope contract as [[init-workspace-isolation!]]: callers
   bind [[metabase.driver.connection/with-admin-connection]] before invoking."
  {:added "0.59.0" :arglists '([driver database workspace])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti grant-workspace-read-access!
  "Grant read access on the workspace's input namespaces to the workspace's isolated
   user/role. `input` is a sequence of `{:db ?, :schema ?}` maps
   identifying the namespaces to grant access to. Granularity is per-namespace
   (schema-wide / database-wide); per-table grants are not supported.

   Slot semantics by driver:

   - 2-slot schema-having (Postgres, Redshift, ClickHouse): read `:schema`,
     ignore `:db` (connection-bound).
   - 3-slot (Snowflake, SQL Server, BigQuery): read `:db` + `:schema`. `:db`
     falls back to the connection's bound db when absent.
   - schema-less (MySQL): read `:db`; the `qualified-name-components` is `[]`
     and the database name lives in the `:db` slot.

   Same admin-connection-scope contract as [[init-workspace-isolation!]]: callers
   bind [[metabase.driver.connection/with-admin-connection]] before invoking."
  {:added "0.59.0" :arglists '([driver database workspace input])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmulti revoke-workspace-read-access!
  "Revoke the read access that [[grant-workspace-read-access!]] gave the workspace's isolated user/role on each
   schema in `schemas`, a sequence of schema-name strings (database names on ClickHouse), each as the warehouse resolves
   it. The workspace's output schema is never among them, and its privileges there stay.

   Idempotent: a schema the user has no grant on, or one that no longer exists, is skipped without error.

   On return, no permission granted to the user itself reads `schemas`, whoever granted it: none on the schemas, on
   their objects or columns, or on the whole database. Revoke each such permission, or report it: when one survives
   its REVOKE, for example one another role made, or is one the implementation does not revoke, such as CONTROL on the
   whole database, throw an `ex-info` with `:status-code 412` that names it, rather than return. Out of scope, as for
   [[grant-workspace-read-access!]]: what the user reads through a role it is a member of, through PUBLIC, through a
   server-level permission of its login, through an object it owns, or through a view or routine in a schema it keeps,
   and a permission that lets the user give itself access, such as ALTER on a role.

   Refuse with an `ex-info` carrying a `:status-code`, and an `:error-code` when the caller should tell the refusal
   apart, when revoking would break something outside the workspace, or when it cannot revoke every grant on the
   schemas. The refusal's message says whether the revokes that ran before it stay. Postgres rolls them back; Redshift
   and SQL Server keep them; ClickHouse keeps them unless its message says that it granted them back.

   The `:default` method refuses with 400 and changes nothing.

   Same admin-connection-scope contract as [[init-workspace-isolation!]]: callers
   bind [[metabase.driver.connection/with-admin-connection]] before invoking."
  {:added "0.66.0" :arglists '([driver database workspace schemas])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod revoke-workspace-read-access! :default
  [driver _database _workspace _schemas]
  (throw (ex-info (format "The %s driver cannot remove input schemas from a workspace. Nothing was changed."
                          (name driver))
                  {:status-code 400})))

(defmulti validate-impersonated-query
  "Validates a query for impersonation. Returns the query if it is valid and throws otherwise."
  {:added "0.60.0" :arglists '([driver query])}
  dispatch-on-initialized-driver
  :hierarchy #'hierarchy)

(defmethod validate-impersonated-query :default [_driver query] query)
