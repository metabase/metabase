---
title: Driver interface changelog
summary: Changes to the Metabase driver interface, listed by release.
nav: false
---

# Driver Interface Changelog

## Metabase 0.67.0

- `metabase.driver.sql-jdbc.execute/execute-update!` `[driver stmt sql]` -- new multimethod that executes a write and
  returns the number of rows it affected. The `:sql-jdbc` default calls `.executeUpdate`, so most drivers need no
  change. Override it if your JDBC driver throws after running a write that returns rows, because Metabase then reports
  a failure for a write that was saved. An override may return 0 for such writes. When the query has parameters, `stmt`
  is a `PreparedStatement` that already holds the SQL, so don't pass `sql` to it.

- Drivers with `:mysql` as a parent now use version 3 of the MariaDB client, which has other classes, options and
  defaults than version 2. Check any client classes and connection options that your driver uses.

- `metabase.driver/current-user-table-privileges`: data tests now read a database's default-login privileges only for
  action tests. A method that takes no options, which gets an arity error, now gets only the action tests on its
  databases refused.

- `metabase.driver.sql/unqualified-names-only-in-default-schema?` `[driver details default-schema]` -- new multimethod
  that says whether a table name without a schema, in SQL that runs on a connection opened with `details`, can name only
  a table of `default-schema`. The default is `false`, and a workspace then refuses native SQL with a name that may be a
  copied table of another schema. Override it for a warehouse that looks for such a name in one schema only, and return
  `true` only when the connection is certain to use `default-schema`. ClickHouse does.

- New driver feature `:percentile-aggregations/discrete`: the driver can compute discrete percentiles, i.e.
  `:percentile` and `:median` clauses whose options carry `:percentile-type :discrete`, which return an actual value
  from the column instead of interpolating between the two nearest values. It defaults to false for every driver,
  including `:sql`. A driver that declares it must honor the option in its `:percentile` and `:median`
  implementations; you can use `metabase.lib.core/percentile-type` to check which type to use when compiling these
  clauses. The `:sql` default emits `PERCENTILE_DISC(p) WITHIN GROUP (ORDER BY x)` for a discrete `:percentile`, and
  compiles a discrete `:median` as a discrete `:percentile` of 0.5, so a driver whose database has standard
  `PERCENTILE_DISC` only needs to declare the feature.

- Every driver: if your `:median` implementation delegates to `:percentile`, pass the clause's options through
  instead of `{}`, whether or not the driver declares `:percentile-aggregations/discrete`. `[:sql :percentile]` now
  validates the clause, so with `{}` every median fails the schema check in dev and tests. In prod, if the driver
  declares the feature, a discrete median compiles as a continuous one.

- New registered HoneySQL functions in `metabase.util.honey-sql-2`, used as qualified keywords like
  `::h2x/percentile-cont`: `[::h2x/percentile-disc expr p]` compiles to
  `PERCENTILE_DISC(p) WITHIN GROUP (ORDER BY expr)`, and `[::h2x/percentile-within-group fn-name expr p]` compiles to
  the same form with the SQL function named by the string `fn-name`, for databases whose percentile aggregate has
  another name, e.g. `"APPROX_PERCENTILE_DISC"`.

## Metabase 0.66.0

- New driver feature `:metadata/table-row-count-estimates`: declare it when `describe-database` gives each table an
  `:estimated_row_count` from the database's catalog. Sync then keeps a table's stored estimate when the table comes
  without the key, and an explicit nil clears it. Sync may call `database-supports?` for this feature with a nil
  database. The helpers `metabase.driver.sql-jdbc.sync/with-row-count-estimates` and
  `metabase.driver.sql-jdbc.sync/row-count-estimates` add the estimates of a catalog query to a driver's tables.
  MySQL, SQL Server, Oracle, ClickHouse and Snowflake declare it, so their children inherit it; a child whose database
  has no such catalog must declare it false.

- `metabase.driver/current-user-table-privileges` and `metabase.driver.sql-jdbc.sync/current-user-table-privileges`
  take an option `:timeout-seconds`: the longest that each statement the method sends may run. Data tests pass 30 when
  they read the privileges of a database's default login. A method must accept options, as its arglists declare; a
  method that takes none gets an arity error, and every data test on its databases is refused. Postgres, SQL Server and
  Oracle honor the option; a driver that supports `:table-privileges` and `:transforms/testing` should too.

- `metabase.driver/revoke-workspace-read-access!` `[driver database workspace schemas]` -- new multimethod, the
  inverse of `grant-workspace-read-access!`, called when input schemas are removed from a live workspace. A driver that
  supports `:workspace` and whose workspaces have input schemas must implement it; Postgres, Redshift, ClickHouse and
  SQL Server do. The `:default` method throws a 400. An implementation must:
  - revoke, or report in the 412 below, every permission granted to the workspace user that reads a schema of
    `schemas` (a sequence of schema-name strings, database names on ClickHouse), matching each name as the warehouse
    resolves it. SQL Server reports CONTROL on the whole database rather than revoke it;
  - skip, without error, a schema the user holds nothing on or that no longer exists;
  - leave the workspace's output schema alone;
  - read the grant catalog afterwards, and throw an `ex-info` with `:status-code 412` that names each permission
    that survived, such as one another role granted, or that it reports;
  - say in the message of any refusal whether the revokes that ran before it stay;
  - run under `metabase.driver.connection/with-admin-connection`, which the caller binds.

  Out of scope, as for `grant-workspace-read-access!`: what the user reads through a role it is a member of, through
  PUBLIC, through a server-level permission of its login, through an object it owns, or through a view or routine in a
  schema it keeps, and a permission that lets the user give itself access, such as ALTER on a role.

- New multimethod `metabase.driver/table-random-sample` and feature flag `:table-random-sample`, false by default. A
  driver that supports the flag gives sync a better sample of a table's rows for fingerprints than the first rows, and
  says how it read them: `{:method :block | :row | :first-rows | :unspecified, :fraction f, :runs n, :result r}`. The
  options, `:metabase.driver/table-random-sample.options`, are `:rows` (the sample size), `:row-count` (the row count
  estimate) and `:truncation-size`; the options and the result are closed maps. The sample uses the engine's own
  sampling syntax, so declare the flag for the driver itself, as `(= driver :my-driver)`: sync calls the method only
  for a driver that supports the flag, so a child driver keeps its own `table-rows-sample` unless it declares the flag
  too. `table-rows-sample` does not change and stays the fallback: sync uses it when the new method throws an
  Exception that is not a connection failure, returns the wrong shape, or takes longer than the time limit of the
  fingerprint step's driver calls, and then for the rest of the run for that database. An Error, an interrupt and a
  connection failure are rethrown. Sync stores the method with each fingerprint, in
  `metabase_field.fingerprint_origin`.

- New multimethod `metabase.driver.sql.query-processor/table-sample->honeysql`, for a SQL driver's built-in block
  sample (such as `TABLESAMPLE SYSTEM`). It returns the `FROM` item for a compiled table identifier and
  `{:percent p}`. The compiler calls it for a query stage with `:table-sample`. The `:sql` default throws. To use it
  for sync, also implement `metabase.driver/table-random-sample` as a call to
  `metabase.driver.common.table-rows-sample/block-sample`, and support `:table-random-sample`. A driver with its own
  `apply-top-level-clause` for `:source-table` must call the new method itself. The Postgres and SQL Server drivers
  use it.

- New multimethod `metabase.driver/table-statistics` and feature flag `:table-statistics`, false by default. A driver
  that supports the flag gives what its database's catalog knows about a table and its fields, at a cost no higher
  than `:max-cost` (`:metadata`, catalog reads only, or `:scan`, which may read the table's data): `{:row-count {:value
  n :origin o}, :fields {field-id {:fingerprint {:global {:distinct-count n :nil% f}}, :values {:complete? b :declared? b
  :values [...]}, :origin o, :parts {part o}}}}`, with only the parts it has. Of a fingerprint, only the global distinct
  count and nil fraction are taken; an answer with another fingerprint part is refused. The schemas are
  `:metabase.driver/table-statistics.options` and `:metabase.driver/table-statistics.result`, closed maps. The default
  returns `{}`. The statistics depend on the engine's catalog, so declare the flag for the driver itself, as
  `(= driver :my-driver)`: a child driver that does not declare it is not asked, and one that does may use the method
  it inherits. Sync calls the method once for each table in the fingerprint step, with a time limit. When it throws,
  takes longer than the limit, or takes more than a tenth of the limit, sync uses the sample alone for that database
  for the rest of the run; an Error or an interrupt instead fails the fingerprints of that table, and the next sync
  tries them again.

- `metabase.driver.sql-jdbc.sync/sample-json-row-honeysql` `[driver table-identifier json-field-identifiers
  pk-identifiers]` -- new multimethod that returns the query sync uses to sample rows of JSON columns, to find their
  nested field columns. Each JSON value must come back as JSON text. Override it if the driver reads JSON values as
  something other than text, or if the default query (a join on the first and last PKs) is slow for the database.

- New driver feature `:stage-ctes/nest-single-row-aggregation`. Drivers that use `:stage-ctes` can opt in to put an
  aggregation with no breakouts over a previous stage in its own stage CTE. This is for databases like Postgres that
  do not use an index for `MIN`/`MAX` when the aggregation is in a `SELECT` that has a `WITH` clause. The default is
  `false`.

- While a data test pins the clock (`metabase.query-processor.timezone/with-pinned-now`),
  `metabase.driver.sql.query-processor/current-datetime-honeysql-form` dispatches to one method for every driver. It
  calls the driver's own method to learn the type of its current-time form, and returns a literal of the pinned moment
  with that type: a wall-clock time in the results timezone when the form is untyped or typed `timestamp` or
  `datetime`, and an instant otherwise.

- The `:sql-jdbc` implementation of `metabase.driver/do-with-test-connection` sets the session timezone to the report
  timezone when the database supports `:set-timezone`. A driver that overrides the method without calling the
  `:sql-jdbc` one should set it too, or a data test reads dates in whatever timezone its pooled connection last had.

- Row actions (the implicit actions of models and Data Apps, and table editing) now reach drivers through three new
  multimethods, one row at a time:

  - `metabase.driver/action-create-row!` `[driver database {:keys [table-id pk-columns row]}]` inserts a row and returns
    it as stored.
  - `metabase.driver/action-update-row!` `[driver database {:keys [table-id pk row]}]` updates the one row whose primary
    key is `pk`, and returns `{:before row, :after row}`.
  - `metabase.driver/action-delete-row!` `[driver database {:keys [table-id pk]}]` deletes the one row whose primary
    key is `pk`, and returns `{:before row}`.

  Rows and primary keys are maps of column name to value. A driver that supports `:actions` implements all three;
  `:sql-jdbc` has implementations that most JDBC drivers can use as they are. Drivers no longer implement
  `metabase.actions.core/perform-action!*` for `:model.row/*` or `:table.row/*`.

- The inputs of the `:model.row/*` actions have changed. Each one names its Table and the primary key of its row,
  instead of carrying a legacy MBQL query: `{:database id, :table-id id, :create-row row}` for `:model.row/create`,
  `{:database id, :table-id id, :pk pk, :update-row row}` for `:model.row/update`, and
  `{:database id, :table-id id, :pk pk}` for `:model.row/delete`, where `pk` maps each primary key column's name to
  its value. A driver that still implements `metabase.actions.core/perform-action!*` for a `:model.row/*` action gets
  these inputs, and needs updating.

- `metabase.driver.sql-jdbc.actions/prepare-query*` is deprecated, and no longer called; it is kept only so that
  drivers that implement it still load. It was only used to add `RETURNING *` to an insert; to do that, implement
  `metabase.driver/action-create-row!` with
  `(metabase.driver.sql-jdbc.actions/create-row! driver database args {:returning? true})`, as Postgres does.

- Added new driver feature flag `:actions/bulk`, which says whether a row action may act on several rows in one call.
  Without it such a call fails with a 400. Drivers that support it should make the whole call atomic. It is true for
  every `:sql-jdbc` driver that supports `:actions`, since the `:sql-jdbc` implementation runs the call in one
  transaction; turn it off for a `:sql-jdbc` driver whose row methods don't run on that transaction's connection.
  Table editing (`:actions/data-editing`) acts on several rows at once, so a driver that supports it should support
  `:actions/bulk` too.

- Added new driver feature flag `:jdbc/set-max-rows`, which says whether `metabase.driver/query-on-connection` may cap
  a query's rows with `Statement.setMaxRows`. It is true for every `:sql-jdbc` driver except Redshift, where a capped
  query in a data-test run left the transaction aborted. Without it, the query streams and the reader stops at the cap.
  Return false for a driver where a capped query breaks the transaction it runs in.

- New test-only features `:test/python-transforms-without-atomic-renames` and `:test/python-transforms-without-renames`.
  A driver with `:transforms/python` but not `:atomic-renames` replaces a Python transform's target non-atomically,
  and `metabase.transforms.execute-test/python-transform-replace-strategy-test` now fails unless the driver's test
  extensions acknowledge that. Support `:test/python-transforms-without-atomic-renames` if the driver supports
  `:rename`, and `:test/python-transforms-without-renames` if it doesn't. Better, implement
  `metabase.driver/rename-tables!*` and support `:atomic-renames`.

- `metabase.driver/url-building-detail-keys` `[driver]` -- new multimethod returning the connection-detail keys whose
  values the driver splices into its connection URL. Metabase refuses a value of one of these that contains `?`, `&`,
  `;` or `#`, even percent-encoded. Defaults to `[:host :port :db :dbname :catalog :account]`; override it if one of
  those keys holds something else, such as a whole connection string (H2) or a file path (SQLite).

- `metabase.driver/disallowed-connection-parameters` names now match ignoring percent-encoding, `_ . - +` and
  whitespace as well as case.

- The admin connection removed in 0.65.0 is back, for workspace provisioning:
  `metabase.driver.connection/with-admin-connection`, `metabase.driver.connection/database-admin-details`, the
  `:admin` connection type, `metabase.driver.common/admin-connection-option` and
  `metabase.driver.util/fields-hidden-for-admin-connection`, and a Database's `:admin_details`.

- Added new driver feature flag `:mbql-5-native-query-execution`, which signifies that the driver's implementations of
  `metabase.driver/execute-reducible-query`, `metabase.driver/execute-write-query!`, and
  `metabase.driver/query->remark` expect native MBQL queries in the MBQL 5 shape rather than the legacy MBQL shape.
  This is more performant, since we don't need to convert MBQL 5 queries back to legacy queries just to execute them.

  In 66, this defaults to `false` for non-JDBC drivers, and `true` for drivers deriving from `:sql-jdbc`; in a future
  release it will change to `true` and in 69 or later it will be removed entirely as all drivers will be expected to
  execute MBQL 5 native queries directly.

  See notes in `metabase.driver/execute-reducible-query`'s docstring on the differences between the two shapes.

- A driver that does not support `:mbql-5-native-query-execution` is now handed only the native query in the legacy
  MBQL shape, `{:type :native, :native {:query ..., :params ...}}`. A query that was compiled from MBQL no longer has
  `:type :query` or the legacy MBQL inner query under `:query`. The MBQL 5 stages it was compiled from are under
  `:qp/original-stages`, the same as in the MBQL 5 shape.

- Various legacy MBQL utility functions that were deprecated in 57 have been removed from `driver-api`:
  `aggregation-at-index`, `assoc-field-options`, `expression-with-name`, `field-options`, `normalize-token`,
  `query->source-table-id`, and `update-field-options`.

- `metabase.driver-api.core/query->max-rows-limit` and `metabase.legacy-mbql.util/query->max-rows-limit`, deprecated
  in 0.57.0, have been removed. Use `metabase.lib.limit/max-rows-limit` instead, which is the MBQL 5 equivalent.

- `->legacy-MBQL` has been removed from the `driver-api`, and `metabase.lib.core/->legacy-MBQL` and
  `metabase.lib.convert/->legacy-MBQL` no longer exist. Converting queries to Legacy MBQL is no longer supported.

- `metabase.driver/substitute-native-parameters`, deprecated in 0.62.0, has been removed. Implement
  `metabase.driver/substitute-native-parameters-in-stage-method` instead.

- `metabase.driver/splice-parameters-into-native-query`, deprecated in 0.51.0, has been removed. To compile a query
  with its parameters inline, check `metabase.driver/*compile-with-inline-parameters*` in your implementation of
  `metabase.driver/mbql->native`.

- The `metabase.driver.sql.util.unprepare` namespace and its `unprepare-value` method, deprecated in 0.51.0, have been
  removed. Implement `metabase.driver.sql.query-processor/inline-value` instead.

- `metabase.driver.sql-jdbc.execute/connection-with-timezone`, deprecated in 0.47.0, has been removed, and Metabase no
  longer calls implementations of it. Implement `metabase.driver.sql-jdbc.execute/do-with-connection-with-options`
  instead.

- `metabase.driver.sql/set-role-statement`, deprecated in 0.61.0, has been removed, and Metabase no longer calls
  implementations of it. Implement `metabase.driver.sql-jdbc/set-role-statement` instead, which also takes the
  `java.sql.Connection`.

- `metabase.driver.sql-jdbc.sync.interface/alter-columns-sql`, deprecated in 0.54.0, has been removed, along with its
  re-export in `metabase.driver.sql-jdbc.sync`. Metabase no longer calls implementations of it. Implement
  `metabase.driver.sql-jdbc.sync/alter-table-columns-sql` instead. The SQL that `alter-columns-sql` generated for
  `:sql-jdbc` now comes from the `:sql-jdbc` method of `alter-table-columns-sql`.

- The legacy MBQL schemas `mbql.schema.DateTimeValue`, `mbql.schema.Aggregation`, `mbql.schema.OrderBy`,
  `mbql.schema.Query`, `mbql.schema.field`, `mbql.schema.value`, `mbql.schema.FieldOrExpressionDef`, `MBQLQuery`, and
  `Join`, deprecated in 0.63.0, have been removed from `metabase.driver-api.core`. They were aliases for schemas in
  `metabase.legacy-mbql.schema`.

- `metabase.driver-api.core/current-user`, which was deprecated, has been removed.

- `metabase.driver-api.core/->legacy-metadata` and `metabase.query-processor.store/->legacy-metadata`, deprecated in
  0.48.0, have been removed. Use Lib metadata directly; its keys are `kebab-case`.

- `driver-api/add-alias-info` now only supports MBQL 5 queries.

- `metabase.driver/disallowed-connection-parameters` now has a `:postgres` method, which Redshift extends.
  If your driver derives from `:postgres` and overrides the method, extend `:postgres`'s list rather than `:sql-jdbc`'s.

- A table returned by `metabase.driver/describe-database` can no longer have a `:visibility_type` key. No bundled
  driver set it. Sync hides tables that match the cruft patterns itself.

- `metabase.driver/connection-hosts` returning an empty list is now a refusal under the `external-only` and
  `allow-private` values of `MB_WAREHOUSE_ALLOWED_NETWORKS`. Only `:h2`, `:sqlite` and drivers derived from them are
  exempt, because their database can be a local file. Under `allow-all` nothing changes. If your driver's database is
  a local file and it returns an empty list, instances that run under one of those two policies will refuse its
  connections.

## Metabase 0.65.3

- `metabase.driver.sql-jdbc.execute/impl-error-in-query?` `[driver exception]` identifies query errors raised while
  reading rows. The default recognizes SQLState classes `21`, `22`, `23` and `42`. Override it to add vendor query
  error codes or exclude SQLStates that also cover operational failures. Unknown failures remain QP errors;
  cancellation takes precedence over query-error evidence.

- `metabase.driver/validate-impersonated-query` `[driver query]` has moved from `:sql-jdbc` to `:sql`, so every
  SQL driver -- not only the JDBC ones -- inherits the check that a connection-impersonated native query is a
  single statement of the allowed type. It now walks native stages nested inside joins as well as the top-level
  ones, and throws rather than returning a verdict when it cannot parse the exact string that would execute.
  A driver that supports `:connection-impersonation` without descending from `:sql` must implement the method
  itself; impersonated native queries on such a driver are refused outright.

## Metabase 0.65.0

- `metabase.driver.sql-jdbc.execute/set-role-if-supported!` moved to
  `metabase.driver.sql-jdbc.connection/set-role-if-supported!`. The JDBC connection pool now sets the connection
  impersonation role on every checkout, so a driver that overrides `do-with-connection-with-options` no longer calls
  it, and `do-with-connection-with-options` no longer sets it either.

- `metabase.driver.connection/effective-details` and `metabase.driver.sql-jdbc.connection/db->pooled-connection-spec`
  resolve a database routing router to the current user's destination. Read connection details through
  `effective-details` and get JDBC connections through the pool, so routing applies; building a connection from raw
  details (`sql-jdbc.conn/connection-details->spec`, `driver.u/can-connect-with-details?`) is a discouraged var
  outside driver namespaces.

- The admin connection is removed: `metabase.driver.connection/with-admin-connection`,
  `metabase.driver.connection/database-admin-details`, the `:admin` connection type,
  `metabase.driver.common/admin-connection-option` (and its `"admin-connection"` `visible-if` marker) and
  `metabase.driver.util/fields-hidden-for-admin-connection` are gone, and a Database no longer has `:admin_details`.
  A driver's `normalize-db-details` normalizes only `:details` and `:write_data_details`.

- `metabase.driver/disallowed-connection-parameters` `[driver]` -- new multimethod returning the names of client
  connection parameters a user may never set, whether in `:additional-options` or as a detail key. Metabase refuses
  details that set one when a connection is tested, when a connection pool is created, and when a Database is saved.
  Names match case-insensitively and as substrings. Extend the parent's list rather than replacing it:

  ```clj
  (defmethod driver/disallowed-connection-parameters :my-driver
    [driver]
    (into ((get-method driver/disallowed-connection-parameters :sql-jdbc) driver) ["someClassNameProperty"]))
  ```

- New driver feature `:stage-ctes`. It lets drivers opt in to compiling multi-stage queries with CTEs instead of nested
  subselects. Drivers should only do this if they satisfy all of the criteria in the comment for this feature in
  `metabase.driver/features`.

- `driver/native-query-table-refs` has been removed. Nothing calls it anymore, so drivers that implement it should
  delete their `defmethod`, which no longer compiles.

- `driver/native-query-deps` can now return `{:unresolved-table {:schema ... :table ...}}` for a table the query names
  that matches no synced table or transform target. Dependency tracking recomputes such a query once sync finds the
  table. Drivers built on `:sql` get this from `metabase.sql-tools.core/referenced-tables`.

- `driver-api/default-query->remark` now includes the following fields when they are set: `userID`, `queryType`,
  `queryHash`, `accountID`, `dashboardID`, `cardID`, `pulseID`, `context`, and `databaseID`. Drivers that override
  `driver-api/query->remark` and add some of these fields to the default remark should remove them.

- `driver-api/query->remark-data` has been added. It returns the data of the default query remark as a map, so that
  drivers that format the remark in a different way (for example as JSON) include the same data.

## Metabase 0.64.0

- Date and time functions that depended on the `start-of-week` setting now take a `time-config` map as their first
  argument. Drivers should call the `driver-api` versions instead, which take the old arguments and fill in the
  instance's time config:

  - `metabase.util.date-2/extract` → `driver-api/date-extract`
  - `metabase.util.date-2/truncate` → `driver-api/date-truncate`
  - `metabase.util.date-2/bucket` → `driver-api/date-bucket`
  - `metabase.util.date-2/range` → `driver-api/date-range`
  - `metabase.util.date-2/comparison-range` → `driver-api/date-comparison-range`
  - `metabase.lib.core/desugar-filter-clause` → `driver-api/desugar-filter-clause`
  - `metabase.lib.core/negate-boolean-expression` → `driver-api/negate-boolean-expression`

  Drivers that call the `driver-api` versions will not need to change if the time config gains more options, or these
  functions gain more arguments.

  The `metabase.util.date-2` arities without `t`, which used the current time, have been removed.
  With a config argument in front, a call written for the old signature, such as `(truncate t :day)`, would have
  quietly matched one of them and used the current time instead of `t`.
  Without them it fails with an arity error, and so will calls that miss any argument added later.
  Callers of those arities should pass the current time as `t`, e.g. `(t/zoned-date-time)`.

  The `:first-day-of-week`, `:first-week-of-year`, and `:week-of-year` methods of `metabase.util.date-2/adjuster` now
  take the start of the week as their last argument, e.g. `(driver-api/start-of-week)`.

- `metabase.driver.sql.normalize/default-schema` now takes the database as well as the driver:
  `[driver database]`. The schema an unqualified table reference resolves to is a property of the connection for a
  driver that opens a database where others have a default schema — ClickHouse now answers with the database its
  connection opened, where before it inherited `"public"` from `:sql`. `database` may be nil when the caller has none
  in hand, and such a driver answers nil for it.

- New feature `:transforms/testing` -- whether the driver can run transform test suites against temp tables. Drivers
  with this feature implement the new multimethods `metabase.driver/temp-table-name` `[driver]`,
  `metabase.driver/compile-create-temp-table` `[driver {:keys [table query]}]`,
  `metabase.driver/compile-drop-temp-table` `[driver table]`,
  `metabase.driver/do-with-test-connection` `[driver database f]`,
  `metabase.driver/execute-on-connection!` `[driver conn query]` and
  `metabase.driver/query-on-connection` `[driver conn query {:keys [max-rows]}]`.

- `metabase.driver.sql-jdbc.execute/cancelation-poisons-connection?` `[driver]` -- whether canceling a `Statement`
  leaves the `Connection` unfit for the next query, so that it must be discarded rather than returned to the
  connection pool. The query processor cancels a `Statement` whenever reduction stops before the `ResultSet` runs out
  of rows, which abandons a result set the server is still producing. Defaults to `false`, because most drivers
  recover on their own; `:sqlserver` overrides it to `true`.

- `metabase.driver/validate-impersonated-query` `[driver query]` now has a `:sql-jdbc` implementation that
  enforces, for every JDBC driver, that a connection-impersonated native query is a single statement.

- `metabase.driver/workspace-isolation-details` `[driver database workspace]` -- new workspace-isolation
  multimethod. Computes the isolation identifiers (`:schema`, and driver-specific `:database_details` such as
  user/password) for a workspace *before* any warehouse work happens; `init-workspace-isolation!`,
  `grant-workspace-read-access!`, and `destroy-workspace-isolation!` now receive those identifiers on the
  `workspace` map instead of computing them internally. `:sql-jdbc` drivers inherit a default implementation
  (deterministic schema/user names plus a random password); non-JDBC drivers that support workspaces must
  implement it themselves.

- `metabase.driver/check-isolation-permissions`, added in 0.59.0, has been removed. Permission problems now
  surface as failures from `init-workspace-isolation!`/`grant-workspace-read-access!` themselves.

- Added a `:native-pivot-tables` driver feature flag for drivers that can compile a pivot query as a single
  `GROUP BY GROUPING SETS (...)` statement instead of the legacy multi-query path. Drivers that opt in must also
  derive from `:sql` (which provides the `:pivot` clause compiler). Defaults to `false`.

- The `:sql-mbql5` abstract driver has been removed, and the `:sql` driver now compiles MBQL 5 directly. SQL drivers
  must handle MBQL 5 clause shapes (options map as the second element) in their `sql.qp/->honeysql` implementations.
  The transitional multimethods added in 0.61.0 to support both MBQL formats (e.g. `sql.qp/mbql-clause-with-opts`,
  `sql.qp/compile-mbql`) have been removed along with the legacy `:sql` implementations they dispatched to.

- `metabase.driver.sql-mbql5.pivot/pivot-grouping-hsql` `[driver exprs]` -- produces the HoneySQL
  form for the pivot-grouping bitmask. The default emits `GROUPING(exprs...)` (the Postgres/Oracle/Snowflake
  multi-arg extension); drivers whose SQL dialect uses a different function or shape override this method.

- `metabase.driver.sql.pivot/null-pad-breakout-hsql` `[driver breakout breakout-expr]` -- produces the HoneySQL form
  used to null-pad a dropped-breakout column in a `UNION ALL` branch of the pivot compiler's UNION ALL path (the
  fallback used when the driver lacks `:native-pivot-tables` or the query has window-function
  aggregations). `breakout` is the MBQL breakout clause (with `:base-type` in its options); `breakout-expr` is its
  compiled HoneySQL form. Default is bare `NULL`, which most dialects infer from sibling `UNION ALL` branches.
  Dialects that don't coerce untyped `NULL` across branches override to emit `CAST(NULL AS <type>)`, typically by
  mapping the breakout `:base-type` to a driver-specific SQL type name.

- `metabase.driver.sql.query-processor/apply-cte-hoist?` `[driver]` -- whether a `UNION ALL` pivot compiled for `driver`
  should hoist the shared pre-pivot subquery into a `WITH` binding that every branch references by alias, rather
  than inlining it once per branch. Defaults to `true`.

- `:native-pivot-tables` is now enabled for `:hive-like` drivers.
  Hive-family dialects synthesise the pivot-grouping bitmask from single-arg `GROUPING(x)` calls.

- Index Manager: drivers can now read and create table indexes, in the broad sense (secondary indexes, sort keys,
  distribution keys, clustering, etc.). New driver feature flags:

  - `:index/fetch` -- the driver can read the indexes that physically exist on a table. Implemented by Postgres,
    ClickHouse, and Redshift.

  - `:index/standalone-create` -- the driver can create an index on a transform's target table as a standalone
    statement after the table is created. Implemented by Postgres.

  - `:index/inline-create` -- the driver inlines an index into the table-creation statement itself (e.g. Redshift
    `SORTKEY`) rather than creating it afterwards. Such drivers render the index from the `:indexes` key of the
    transform details when they build the creation statement: in `metabase.driver/compile-transform` (the CTAS for a
    SQL transform) and/or `metabase.driver/create-table!` (the CREATE TABLE for a Python transform). Implemented by
    Redshift.

  New driver methods:

  - `metabase.driver/fetch-table-indexes` `[driver database schema table]` -- reads a table's physical indexes,
    returning them as a vector of normalized index maps. Drivers declaring `:index/fetch` implement it; the default
    implementation throws.

  - `metabase.driver/supported-index-methods` `[driver database]` -- returns the index methods the driver supports as
    a map of `index-kind` to a metadata map carrying at least `:lifecycle` (`:standalone` or `:inline`). Defaults to
    `{}`.

  - `metabase.driver/compile-create-index` `[driver schema table structured]` -- compiles a `:standalone` index into
    the DDL statement(s) that create it.

  - `metabase.driver/humanize-index-error-message` `[driver message]` -- trims the message of an exception raised by
    `fetch-table-indexes` or by index DDL before it is shown to the user. Defaults to returning it unchanged;
    ClickHouse drops the `(version ...) (queryId=...)` tail its server appends.

  - `metabase.driver.sql-jdbc.sync.interface/db-tables` is now a multimethod for retrieving JDBC metadata
    tables. SQL JDBC drivers can override this method to customize which database objects are discovered during sync.

  - `metabase.driver-api.core/aggregation-name` is now deprecated, as it operates on legacy MBQL; use
    `metabase.driver-api.core/mbql-5-aggregation-name` going forward.

  - The method signature for `metabase.driver/substitute-native-parameters-in-stage-method`, introduced in 63, has
    changed; please update your implementations accordingly.

## Metabase 0.63.0

- `metabase.driver/refresh-table-stats!` `[driver database schema table transform-type]` -- refreshes table
  statistics (e.g. `ANALYZE`) after a transform run. Defaults to a no-op.

- `metabase.driver/describe-table-fks`, deprecated in 0.49.0, has been removed. Please implement
  `metabase.driver/describe-fks` instead. This method is now required for drivers that support
  `:metadata/key-constraints`.

  - JDBC-based drivers can implement `metabase.driver.sql-jdbc.sync.describe-table/describe-fks-sql` to take advantage
    of a more performant shared `:sql-jdbc` implementation of `describe-fks`; if they do not implement this method
    they will fall back to a default implementation of `describe-fks` that uses JDBC metadata for each matching table,
    similar to the old default implementation of `describe-table-fks`.

  - The `metabase.driver.sql-jdbc.sync/describe-table-fks` helper function has been removed, but helper functions
    `metabase.driver.sql-jdbc.sync/reducible-fks-for-tables-matching-options` and
    `metabase.driver.sql-jdbc.sync/reducible-table-fks-from-jdbc-metadata` have been added for use if you want to
    write an implementation that works on a per-table basis similar to how the old `describe-table-fks` method worked.

  - `metabase.driver-api.core/reducible-sync-tables` has been exposed in the driver API to fetch a set of matching
    tables that match the `{:schema-names ... :table-names ...}` options passed to `describe-fks`, useful if you want
    to implement a version that fetches FK metadata on a per-table basis.

  - The `:describe-fks` driver feature flag has been removed as a feature since it is no longer needed to differentiate
    between the aforementioned FK description methods; you should remove any `metabase.driver/database-supports?`
    implementations for it.

## Metabase 0.62.0

- `sql.params.substitution/field->clause`, `to-clause`, `desugar-filter-clause`, `wrap-value-literals-in-mbql`, and
  `date-string->filter`, introduced in 0.61.0, have been removed; they are no longer necessary. They have been
  replaced by a single method, `sql.params.substitution/->honeysql`, which compiles an MBQL 5 clause to HoneySQL with
  the given options.

- The `metabase.driver.commmon.parameters` and `metabase.driver.commmon.parameters.parse` namespaces, deprecated in
  0.57.0, have been removed. Please use the Lib implementations instead. Relevant functions are aliased in
  `metabase.lib.core`, for example `metabase.lib.core/parse-parameters`, `metabase.lib.core/parsed-parameter`, and
  `metabase.lib.core/parsed-parameter?`.

- The `metabase.driver.common.parameters.dates` and `metabase.driver.common.parameters.operators` namespaces,
  deprecated in 0.57.0, have been removed. Use the equivalent QP namespaces instead:
  `metabase.query-processor.parameters.dates` and `metabase.query-processor.parameters.operators`, respectively. These
  namespaces return MBQL 5 clauses rather than MBQL 4; use `metabase.lib.core/->legacy-MBQL` if needed until your
  driver has been fully updated to MBQL 5.

- `metabase.driver.sql.parameters.substitution/align-temporal-unit-with-param-type`, deprecated in 0.49.0, has been
  removed.

- `metabase.driver-api.core/desugar-filter-clause`, `metabase.driver-api.core/negate-filter-clause`, and
  `metabase.driver-api.core/simplify-compound-filter`, deprecated in 0.57.0, have been removed; use the
  `metabase.lib.core` versions instead. The new versions operate on MBQL 5 instead of MBQL 4.

- Added `metabase.driver.sql/table-qualification-style` multimethod. Returns one of
  `:table-qualification-style/{table,schema-table,db-table,db-schema-table}` describing the per-driver
  SQL identifier shape. Used by workspace table remapping
  (`metabase-enterprise.workspaces.core/engine-namespace-positions`) to decide tuple shape when
  storing `:model/TableRemapping` rows and matching AST positions during query rewriting. Defaults
  to `:table-qualification-style/schema-table` -- the common case, so Postgres/Redshift/H2/ClickHouse
  need no override. Drivers that emit `db.table` (MySQL) override to
  `:table-qualification-style/db-table`; drivers that emit `db.schema.table` (SQL Server, BigQuery)
  override to `:table-qualification-style/db-schema-table`. Drivers that emit a bare `table` use
  `:table-qualification-style/table`.

- Added `metabase.driver.sql/db-slot-value` multimethod. Returns the `:db` AST slot string (catalog,
  project id, etc.) for a `Database` row. Required for `:table-qualification-style/db-table` and
  `:table-qualification-style/db-schema-table` drivers; the default returns `nil`. Overridden by
  MySQL and SQL Server (`(:db (:details db))`) and BigQuery (`(:project-id (:details db))`).

- Added `metabase.driver/qualified-name-components` multimethod. Returns the ordered subset of
  `#{:db :schema}` identifier positions a driver populates when referencing a table in compiled
  SQL. Defaults to `[:schema]`. Drivers that emit bare table names (Mongo) override to `[]`;
  MySQL overrides to `[:db]` (its "database" rides on the connection but participates as the
  `:db` AST slot for cross-DB consumers); drivers that emit a 3-part `catalog.schema.table`
  identifier (SQL Server, BigQuery) override to `[:db :schema]`.

- The `metabase.driver.common.parameters.values` namespace, deprecated in 0.57.0, has been removed. Use the equivalent
  QP namespace, `metabase.query-processor.parameters.values`, instead. Note that this namespace operates on MBQL 5
  rather than MBQL 4.

- `metabase.driver/substitute-native-parameters` has been deprecated; `substitute-native-parameters-in-stage-method`
  replaces it. The new method operates on MBQL 5 rather than MBQL 4. `substitute-native-parameters` is no longer
  called in Metabase 0.62.0+; on the off chance that you implemented it, please implement
  `substitute-native-parameters-in-stage-method` instead as soon as possible.

- `metabase.driver-api.core/wrap-value-literals-in-mbql` has been removed; use
  `metabase.driver-api.core/wrap-value-literals-in-mbql5` instead.

## Metabase 0.61.0

- Added the following driver multimethods to support MBQL5 compilation migration:
  - `sql.qp/compile-mbql` - Compiles an MBQL inner query to HoneySQL.
  - `sql.qp/mbql-clause-with-opts` - Returns an MBQL clause in the desired MBQL format of the driver.
  - `sql.qp/expression-by-name` - Gets an expression from a query or stage (`*inner-query`) by name.
  - `sql.qp/aggregation-name` - Returns the name of an aggregation clause.
  - `sql.qp/over-order-by->honeysql` - Returns the HoneySQL for an order by clause in the over clause of a window function.
  - `sql.qp/clause-value-idx` - Returns the index of the value in a value clause.
  - `sql.qp/breakout-options-index` - Returns the index of options in a breakout clause.
  - `sql.params.substitution/field->clause` - Returns an MBQL field clause with the given options.
  - `sql.params.substitution/to-clause` - Helper to dispatch to `params.ops/to-clause` or `qp.params.ops/to-clause`.
  - `sql.params.substitution/desugar-filter-clause` - Helper to dispatch to `driver-api/desugar-filter-clause` or `lib/desugar-filter-clause`.
  - `sql.params.substitution/wrap-value-literals-in-mbql` - Helper to dispatch to `driver-api/wrap-value-literals-in-mbql` or `driver-api/wrap-value-literals-in-mbql5`.
  - `sql.params.substitution/date-string->filter` - Helper to dispatch to `params.dates/date-string->filter` or `qp.params.dates/date-string->filter`.

  These methods have implementations for the `:sql` and `:sql-mbql5` drivers. Concrete drivers should *not* need to
  implement these methods. Drivers can opt-in to MBQL5 compilation by adding the `:sql-mbql5` driver as a parent, and updating the `sql.qp/->honeysql`
  methods to handle the clause options argument as the second parameter. See the `:h2` driver in https://github.com/metabase/metabase/pull/71439 for
  an example. Drivers will need to be migrated to work with MBQL5 compilation over the next three releases by v64. After v64 these methods will be deprecated
  in favour of the `:sql-mbql5` implementations once all drivers have been migrated.

- Added a `driver` parameter to `sql.qp/maybe-cast-uuid-for-text-compare`. Any drivers that call this function should
  update it to pass in the `driver` parameter now. An example is in the Snowflake driver's `string-filter` function.

- `driver/field-reference-mlv2`, deprecated in 0.57.0, has now been removed.

- `metabase.driver.sql/set-role-statement` has been deprecated in favor of
  `metabase.driver.sql-jdbc/set-role-statement`, which takes an additional `java.sql.Connection` parameter, so you use
  the connection to call `quote_ident()` or similar for identifier quoting/escaping purposes.

## Metabase 0.60.0

- Added `validate-impersonated-query` multimethod. This is used for drivers to perform validation on impersonated native queries.
  It should return the query if it is valid and throw otherwise.

## Metabase 0.59.0

- Added `sql-jdbc.execute/db-type-name` multimethod. Override this method to customize how your SQL JDBC driver
  retrieves database type names from result set metadata. See the `:mysql` implementation for an example of remapping
  `TINYINT` to `BIT` based on precision.

- Added `metabase.driver/llm-sql-dialect-resource` multimethod. Returns the resource path for dialect-specific LLM prompt instructions, or nil if no dialect-specific instructions exist for this driver.

- Added workspace isolation multimethods for the enterprise workspaces feature:
  - `init-workspace-isolation!`    - Create an isolated schema or database with user credentials for workspace usage.
  - `destroy-workspace-isolation!` - Destroy all database resources created for workspace isolation.
  - `grant-workspace-read-access!` - Grant read access on specified tables to a workspace's isolated user.
  - `check-isolation-permissions`  - Test whether the database connection has sufficient permissions.

- Added support for escaping `LIKE` metacharacters to `:sql` driver's handling of `LIKE` clauses, which are used to
  implement the `:starts-with`, `:ends-with` and `:contains` filters. The default implementation uses backslashes to
  escape backslashes, `%` and `_`, the `LIKE` metacharacters, when the RHS of one of these filters is a literal string.
  Drivers which can handle `x LIKE y ESCAPE '\'` should just work. If a different way of escaping is needed, you can
  override the new multimethod `metabase.driver.sql.query-processor/escape-like-pattern`; see `:sqlserver` which uses
  `[%]` regex character classes. For drivers which already have backslash as the `ESCAPE` default, or don't support
  that `ESCAPE` syntax, override the new multimethod `metabase.driver.sql.query-processor/transform-literal-like-pattern-honeysql`,
  or as a shortcut if the override is an identity function, add the abstract driver
  `:metabase.driver.sql.query-processor.like-escape-char-built-in/like-escape-char-built-in` as a parent of your driver.
  See `metabase.driver.mysql` for an example of using the abstract driver.

## Metabase 0.58.23

- `metabase.driver/connection-hosts` `[driver details]` -- new multimethod returning the host names pointed to for a set
  of connection details. Where `details` is the connection-details map stored
  on the Database row: the values an admin filled into the "Add a database" form, plus anything Metabase derived from them.
  The default implementation parses hostnames out of `:host` and/or `:hostname`.
  The SSH tunnel host is handled externally and should not be returned here.

  If you cannot work out the hosts -- an unparseable connection URI, say -- throw rather than guessing or returning
  an empty list. Metabase turns a throw into a refusal, which is the safe answer; an empty list reads as "these
  details name no hosts" and lets the connection through unchecked. Return an empty list only when the details really
  do name nowhere, as a file-backed database does.

- `metabase.driver/host-carrying-parameters` `[driver]` -- new multimethod returning possible client parameters
  that can carry a host that the client will connect to: a proxy, a failover partner, a token or authentication
  endpoint, an alternate API endpoint, etc.

  ```clj
  (defmethod driver/host-carrying-parameters :sqlserver
    [_driver]
    ["serverName" "failoverPartner" "enclaveAttestationUrl"])
  ```

  To find possible parameter names, `java.sql.Driver/getPropertyInfo` enumerates every parameter it accepts.

- `metabase.driver/non-host-parameters` `[driver]` -- new multimethod naming the parameters that LOOK
  like they might carry a host but have been checked and do not: a certificate's expected hostname, a Kerberos
  principal, a local bind address, a proxy's port, etc. Nothing reads it at connection time; it records that
  somebody looked, so that `host-carrying-parameters` can be checked for completeness in tests against what
  the client says it accepts. Does NOT have to include all non-host parameters. Just ones that sound like they might
  but actually don't.

- `metabase.driver/connection-parameter-hosts` `[driver details]` -- new multimethod returning the host *values*
  those parameters hold, once the details, `:additional-options`, and any driver-specific rewriting have been folded
  in. The default implementation is almost always valid, but exists as a possible multimethod for special cases
  such as when your connection string is somewhere the default implementation cannot see.

- `metabase.driver/routes-connection-through-ssh-tunnel?` `[driver]` -- new multimethod saying whether the driver
  opens its warehouse connection through the SSH tunnel described by the `:tunnel-*` details.
  Defaults to `false`, and to `true` for `:sql-jdbc` and everything beneath it. A non-`:sql-jdbc`
  driver that opens a tunnel itself must implement this.

## Metabase 0.58.0

- Added a `:collate` feature for drivers that support collation settings on text fields

- Added `metabase.driver/compile-insert` to implement incremental transforms.

- All tests in `metabase.query-processor-test.*` namespaces have been moved to `metabase.query-processor.*` (This is
  only relevant if you run individual test namespaces as part of your development workflow).

- Added `metabase.driver/create-index!`, `metabase.driver/drop-index!` multimethods.
  For JDBC databases, a default implementation is provided - and `metabase.driver.sql-jdbc/create-index-sql`,
  `metabase.driver.sql-jdbc/drop-index-sql` can be used to specialize the DDL.
  Creating indexes can accelerate the `MAX` queries that incremental transforms use to determine watermark position.
  These methods run only when the `:transforms/index-ddl` feature is enabled, making them opt-in.

## Metabase 0.57.7

- Added the new `:regex/lookaheads-and-lookbehinds` driver feature flag; by default this is true for all drivers that
  support `:regex` and false for all drivers that do not. If your driver supports regular expressions but does not
  support lookaheads or lookbehinds, add a `metabase.driver/database-supports?` method implementation -- see the
  `:bigquery-cloud-sdk` driver for example.

## Metabase 0.57.0

- Added `metabase.driver/validate-db-details!` multimethod for rejecting connection details that are unsafe to
  persist (independent of whether the database is currently reachable). The default implementation is a no-op.

- `driver/field-reference-mlv2` is now deprecated, and is no longer used. Please remove your implementations.

- The key `metabase.driver-api.core/qp.add.nfc-path` is now more consistently populated; other `qp.add.*` keys no
  longer include parent column names for drivers like MongoDB -- use `qp.add.nfc-path` instead to qualify the
  `qp.add.source-column-alias` with parent column names as needed.

- Added the following driver methods to implement sql transforms.
  - metabase.driver/compile-drop-table
  - metabase.driver/compile-transform
  - metabase.driver/connection-spec
  - metabase.driver/drop-transform-target!
  - metabase.driver/execute-raw-queries!
  - metabase.driver/native-query-deps
  - metabase.driver/run-transform!
  - metabase.driver/table-exists?
  - metabase.driver.sql/default-schema
  - metabase.driver.sql/normalize-name

- Added `metabase.driver/rename-tables!*` multimethod for atomic table renaming operations. Takes a map of {from-table to-table}
  pairs that has been topologically sorted.

- Added `metabase.driver/rename-table!` multimethod for table renaming operations. Takes a single from-table to-table pair.
  Fallbacks to singleton call to `rename-tables!*` if available.

- Added the driver multi-methods `metabase.driver/schema-exists?` and `metabase.driver/create-schema-if-needed!`
  which should be implemented by drivers that support `:schemas` and `:transforms/table`.

- Added `metabase.driver/type->database-type` multimethod that returns the database type for a given Metabase
  type (from the type hierarchy) as a HoneySQL spec. This method handles general Metabase base types.

- Added the following driver multimethods for use with the :dependencies/native feature:
  - driver/native-result-metadata
  - driver/validate-native-query-fields
  - driver.sql.normalize-unquoted-name
  - driver.sql.normalize/reserved-literal
  - driver.sql.references/field-references-impl
  - driver.sql.references/find-returned-fields
  - driver.sql.references/find-used-fields
  - driver.sql/resolve-field

- Added `metabase.driver/insert-from-source!` multimethod that abstracts data insertion from various sources
  into existing tables. This multimethod dispatches on both the driver and the data source type
  (`:rows` or `:jsonl-file`). It allows drivers to optimize based on the data source type and returns the number
  of rows inserted. Default implementations are provided for both `:rows` and `:jsonl-file` source types.

- Added `metabase.driver/insert-col->val` multimethod to parse values for insertion based on driver, data source type
  and column definition. Drivers should implement this when their insertion mechanism needs values converted to proper types.

- `metabase.driver/humanize-connection-error-message` now takes a list of all messages in the exception chain,
  instead of just the top-level message as a string.

- Removed `driver/set-database-used`. Drivers should set default databases in their connection specs instead.

- `metabase.driver.common.table-rows-sample/table-rows-sample`'s optional `:order-by` option should now be something
  you can pass to [[metabase.lib.core/order-by]] -- for example a Lib `:metadata/column` or an [MBQL 5]
  `metabase.driver-api.core/order-by-clause`.

- `metabase.driver-api.core/nest-query` no longer automatically calls `metabase.driver-api.core/add-alias-info` on its
  results, but it also no longer expect its input to have this information. If you were using both of these tools in
  your driver, make sure to change the order in which they are applied so `nest-query` happens first, followed by
  `add-alias-info`. Note that drivers deriving from `:sql` do not need to make any changes, since this is done by the
  base `:sql` driver implementation.

## Metabase 0.56.3

- Added the driver multi-method `driver/describe-database*` that drivers should now implement instead of `driver/describe-database`.
  This provides automatic resilient connection handling for better error recovery when database connections are closed
  during metadata sync operations. Existing drivers implementing `describe-database` will continue to work but should
  migrate to `describe-database*` to benefit from the resilient connection handling.

## Metabase 0.56.0

- Add the testing multi-method `tx/track-dataset` for shared cloud dbs to track loaded datasets for more efficient sharing.

- Join alias escaping has been reworked; when compiling MBQL for a join please use
  `metabase.driver-api.core/qp.add.alias` instead of `:join-alias`. (This is mostly relevant if you have a custom
  `metabase.driver.sql.query-processor/join->honeysql` implementation.)

  Join aliases are no longer globally unique by default, but instead unique within a given level of a query. If you
  need globally unique join aliases, you can pass the new `{:globally-unique-join-aliases? true}` option to
  `driver-api/add-alias-info`.

  Also note that `driver-api/add-alias-info` only adds additional keys to field refs and join maps, and does not
  replace existing keys like `:alias`, `:join-alias`, or `:name`; make sure you use `driver-api/qp.add.alias`,
  `driver-api/qp.add.source-table`, and `driver-api/qp.add.source-alias` respectively.

- Added the driver multi-method `driver/extra-info` for drivers to provide info such as db routing configuration details
  from their `metabase-plugin.yaml` file.

- Extend `datetime()` to accept UTF-8 encoded binary and numbers (unix timestamps) in addition to strings.

- Added a feature `:expressions/today` for drivers that support generating a date for the current day.

- Added the driver multi-method `driver/set-database-used!` for drivers to set a database on the connection with statements like `USE DATABASE`.

- Added the driver feature `:transforms/table` for drivers that support transforms with table as target

## Metabase 0.55.9

- Add multi-method `driver/do-with-resilient-connection` for executing functions in a context where closed connections may be automatically reopened

## Metabase 0.55.0

- Add the multi-method `->date` that allows the driver to control how to cast strings and temporal types to dates.

- Add the multi-method `date-dbtype` that allows the driver to control which types dates are cast to.

- Extend `date()` to accept a DateTime (or DB equivalent) in addition to an ISO string. When given a DateTime, it will truncate it to a date.

- Added a feature `:expressions/datetime` for drivers that support converting iso strings to datetimes

- Added a feature `:expression-literals` for drivers that support expressions consisting of a single string, number, or boolean literal value.

- Added a feature `:multi-level-schema` for drivers that support hierarchical levels between database and schema. Such as databricks' catalog. Defaults to false.

- Added the multi-method `adjust-schema-qualification` that allows drivers to qualify, or unqualify table schemas based on enabling or disabling multi-level-schema support. Drivers may need to implement `sql.qp/->honeysql [driver ::h2x/identifier]` to properly quote fully qualified schemas.

- Added the multi-method `float-dbtype` which returns the name of the float type we coerce to for coercion strategies and the `float()` custom expression function.

- Added a feature `:expressions/float` for drivers that support casting text to floats.

- Added the multi-method `integer-dbtype` that allows the driver to control which type integers are cast to.

- The `metabase.upload` namespace has been replaced with `metabase.upload.core`, but upload type keywords e.g.
  `:metabase.upload/varchar-255` remain unchanged. Make sure you weren't using `::` keywords inside methods like
  `metabase.driver/upload-type->database-type` or `metabase.driver/allowed-promotions` -- make sure you use
  `:metabase.upload/varchar-255` rather than something like `::upload/varchar-255`.

- The `metabase.models.secret` namespace has been replaced with `metabase.secrets.core`; if you were using it please
  update your usages.

- The namespace `metabase.public-settings` has been removed, and settings have been moved to appropriate modules, e.g.
  `site-uuid` now lives in `metabase.system.core`. If you were using this namespace, please update your code
  accordingly. You should be able to find the correct one by looking at how those settings are used in our first-party
  drivers.

- The namespaces `metabase.models.field`, `metabase.models.field-values`, and `metabase.models.table` have been moved
  to `metabase.warehouse-schema.field`, `metabase.warehouse-schema.field-values`, and
  `metabase.warehouse-schema.table` respectively. You shouldn't use these namespaces directly in your drivers, but if
  you did, please update your references.

- `metabase.driver.sql.query-processor/->honeysql` is no longer supported for `:model/Table` (support for this was
  deprecated in 0.48.0) -- methods for this will no longer be used; if you have such a method, migrate it to
  `:metadata/table` instead. If you have a `:model/Table` and need a `:metadata/table` instead (such as in
  implementations of `metabase.driver/table-rows-seq`) you can use `metabase.lib.metadata/table`.

- `metabase.db.metadata-queries` has been removed; the parts meant for usage by drivers have been moved to
  `metabase.driver.common.table-rows-sample`.

- `metabase.util.ssh` has been moved to `metabase.driver.sql-jdbc.connection.ssh-tunnel`.

- `metabase.query-processor.pipeline/*query-timeout-ms*` has been moved to
  `metabase.driver.settings/*query-timeout-ms*`.

- The namespace `metabase.query-processor.context`, deprecated in 0.50.0, has been removed.

- All settings formerly in a `metabase.driver.*` namespace have been moved to `metabase.driver.settings`, and all
  settings formerly in a `metabase.query-processor.*` namespace have been moved to
  `metabase.query-processor.settings`.

## Metabase 0.54.12

- The function `metabase.driver.sql-jdbc.sync/describe-table-fields-xf` now takes a table instead of a database

## Metabase 0.54.11

- The multimethods `metabase.driver.sql-jdbc.sync.interface/active-tables` and `metabase.driver.sql-jdbc.sync.interface/filtered-syncable-schemas`, as well as the functions
  `metabase.driver.sql-jdbc.sync.describe_database/fast-active-tables`, `metabase.driver.sql-jdbc.sync.describe_database/have-select-privilege-fn` and `metabase.driver.sql-jdbc.sync.describe_database/db-tables` now take a database spec instead of a `java.sql.Connection` object.

## Metabase 0.54.10

- Add `metabase.driver/table-known-to-not-exist?` for drivers to test if an exception is due to a query on a table that no longer exists
- Add `metabase.driver.sql-jdbc/impl-table-known-to-not-exist?` for JDBC drivers. This is the implementation of table-known-to-not-exist for jdbc and allows testing directly against `java.sql.SQLException` throwables without worrying about the exception cause chain.

## Metabase 0.54.0

- Added the multi-method `allowed-promotions` that allows driver control over which column type promotions are supported for uploads.

- Added the multi-method `alter-table-columns!`, like `alter-columns!` but accepts additional kw-arg opts.
  Existing implementations of `alter-columns!` will be used by default.

- `alter-columns!` is now marked as deprecated. Drivers
  should seek to implement the new `alter-table-columns!` method.

- The multimethod `metabase.driver.sql-jdbc.sync.interface/alter-table-columns-sql` has been added, like `alter-columns-sql` but accepts additional kw-arg opts. Existing implementations of `alter-columns-sql` will be used by default.

- `metabase.driver.sql-jdbc.sync.interface/alter-columns-sql` is now marked as deprecated. Drivers should seek to implement the new `alter-table-columns-sql` method.

- Added a feature `:test/arrays` and multimethod `native-array-query` to enable the testing of array types for
  databases that support them.

- Added a feature `:expressions/text` for drivers that support casting to text

- Added a feature `:expressions/date` for drivers that support casting text to date

- Added a feature `:expressions/integer` for drivers that support casting text to integer

- Added a feature `:distinct-where` for drivers that support the `distinct-where` function.

- Added a feature `:split-part` for drivers that support the `split-part` function.

## Metabase 0.53.12

- Add `metabase.driver/query-canceled?` for drivers to test if an exception is due to a query being canceled due to user action
- Add `metabase.driver.sql-jdbc/impl-query-canceled?` for JDBC drivers. This is the implementation of query-canceled for jdbc and allows testing directly against `java.sql.SQLException` throwables without worrying about the exception cause chain.

## Metabase 0.53.10

- Added `metabase.driver.sql-jdbc.sync/describe-fields-pre-process-xf` for JDBC drivers. This allows manipulating the results of `metabase.driver.sql-jdbc.sync/describe-fields-sql` without reimplementing `driver/describe-fields`.

## Metabase 0.53.0

- Added the multimethod `bad-connection-details` to allow mocking bad connection parameters for tests.

- Added `driver/dynamic-database-types-lookup` and its `:postgres` implementation. The method generates map
  of `database_type` to `base_type`, for dynamic types, ie. those which are not covered
  by `sql-jdbc.sync/database-type->base-type`. Its original purpose was to enable mapping of user defined enums in
  postgres to appropriate base type in results metadata.

## Metabase 0.52.12

- Added the multimethod `metabase.driver/db-details-to-test-and-migrate`. This can be used to cleanup and migrate ambiguous connection details from previous versions.

## Metabase 0.52.0

- The Docker image for Metabase 0.52.0 now uses Java 21 instead of Java 11. Please make sure to test your driver
  against Java 21 and make sure it works as expected.

  We have found several of our own drivers that run into issues with the security changes introduced in newer JVMs; as
  such, we're currently setting the JVM flag

  ```
  --add-opens java.base/java.nio=ALL-UNNAMED
  ```

  when running Metabase to disable some of these new security checks. If your tests run into issues with Java 21
  without the flag set, try running with it set -- this might fix the problems.

## Metabase 0.51.4

- Another driver feature has been added: `describe-indexes`. If a driver opts-in to supporting this feature, The
  multimethod `metabase.driver/describe-indexes` must be implemented, as a replacement for
  `metabase.driver/describe-table-indexes`.

- The multimethod `metabase.driver.sql-jdbc.sync.describe-table/describe-indexes-sql` has been added. The method needs
  to be implemented if the driver supports `describe-indexes` and you want to use the default JDBC implementation of
  `metabase.driver/describe-indexes`.

## Metabase 0.51.0

- New optional method `metabase.driver/query-result-metadata` has been added for efficiently calculating metadata for
  queries without actually running them. `:sql-jdbc` has been given a default implementation; drivers not based on
  this that can determine result metadata without actually running queries should add their implementations as well
  for better performance when saving Questions. Refer to the method docstring for more information and where to find
  an example implementation.

- Before 0.51.0, to generate SQL queries with inline parameters, Metabase would generate a parameterized SQL string,
  then attempt to parse the SQL replace and replace `?` placeholders with inline values from the driver method
  `metabase.driver.sql.util.unprepare/unprepare-value`. In 0.51.0+, Metabase instead generates these queries using
  Honey SQL 2's `:inline` option, eliminating the need to parse and replace `?` placeholders. As such, the
  `metabase.driver.sql.util.unprepare` namespace has been deprecated; you should remove all usages of it in your driver.

- The `metabase.driver.sql.util.unprepare/unprepare-value` method has been replaced by the new method
  `metabase.driver.sql.query-processor/inline-value`. The signatures of these two functions are the same, and you
  should be able to simply change the all of your `unprepare-value` implementations to `inline-value` instead. See
  [PR #45008](https://github.com/metabase/metabase/pull/45008) for examples of this change.

  For the time being, implementations of `unprepare-value` are used as implementations of `inline-value`
  automatically, but `unprepare-value` is slated for removal in 0.54.0.

- `metabase.driver.sql.query-processor/format-honeysql` is now a multimethod, mainly so you can bind
  `*compile-with-inline-parameters*` if you need to always compile without parameterization.

- The dynamic variable `metabase.driver/*compile-with-inline-parameters*` (default `false`) has been added; drivers
  that can generate parameterized queries should look at its value in their implementation of
  `metabase.driver/mbql->native` and adjust their output accordingly. For `:sql-jdbc`-based drivers that support
  parameterization, this is handled in the shared `metabase.driver.sql.query-processor` code, so you shouldn't need
  to adjust anything here. For `:sql` drivers that do not support JDBC-style parameterized queries you can implement
  `format-honeysql` and bind `*compile-with-inline-parameters*` as discussed above. See the `:athena` driver for an
  example of how to do this.

- `metabase.driver.sql.util.unprepare/unprepare`, which took a parameterized SQL string and de-parameterized or
  "unprepared" it, has been removed. Instead, if you need a query with parameters spliced directly into the SQL,
  bind `metabase.driver/*compile-with-inline-parameters*` as discussed above.

- Similarly, the driver method `metabase.driver/splice-parameters-into-native-query` has been marked deprecated, and
  the default implementation will throw an Exception if called. Rework code that generates parameterized queries and
  then calls `unprepare` or `splice-parameters-into-native-query` with code that generates queries with inlined
  parameters in the first place as discussed above. Tests can use
  `metabase.query-processor.compile/compile-with-inline-parameters` if needed.

- `metabase.query-processor.compile/compile-and-splice-parameters` has been removed; replace usages with
  `metabase.query-processor.compile/compile-with-inline-parameters`.

- The three-arity of `metabase.driver.sql.query-processor/format-honeysql` (which had an additional parameter for
  Honey SQL version) has been removed; replace all usages with the two-arity version. Honey SQL 2 has been the only
  supported version since Metabase 0.49.0.

- The `:skip-drop-db?` option sometimes passed to methods for loading and destroying test data is no longer passed,
  you can remove code that checks for it. Test data code is now better about avoiding unneeded/redundant calls to
  `metabase.test.data.interface/create-db!`, so test data loading code should not need to call `DROP DATABASE IF EXISTS` before loading test data.

- Test data loading for JDBC-based databases has been overhauled somewhat. The multimethod
  `metabase.test.data.sql-jdbc.load-data/load-data!` and helper functions for it have been removed in favor of several
  new simpler to compose and understand multimethods.

- `metabase.test.data.sql-jdbc.load-data/row-xform` is a transducer applied to each row when loading test data. The
  default implementation is `identity`, but you can use `metabase.test.data.sql-jdbc.load-data/add-ids-xform` to add
  IDs to each row (this replaces the removed `metabase.test.data.sql-jdbc.load-data/load-data-add-ids` function) and
  `metabase.test.data.sql-jdbc.load-data/maybe-add-ids-xform` (which replaces
  `metabase.test.data.sql-jdbc.load-data/load-data-maybe-add-ids!` and
  `metabase.test.data.sql-jdbc.load-data/load-data-maybe-add-ids-chunked!`).

- `metabase.test.data.sql-jdbc.load-data/chunk-size` is used to control the number of rows that should be loaded in
  each batch. The default is `200`, but you can implement this method and return `nil` to load data all at once
  regardless of the number of rows. `metabase.test.data.sql-jdbc.load-data/*chunk-size*`,
  `metabase.test.data.sql-jdbc.load-data/load-data-chunked`,
  `metabase.test.data.sql-jdbc.load-data/load-data-all-at-once!`,
  `metabase.test.data.sql-jdbc.load-data/load-data-chunked!`, and other similar functions are no longer needed and
  have been removed.

- `metabase.test.data.sql-jdbc.load-data/chunk-xform` is a transducer applied to each chunk of rows (dependent on
  `chunk-size`) or the entire group of rows if `chunk-size` is `nil`. The default is `identity`. It can be used to
  implement special behavior for each chunk, for example writing the chunk to a CSV file to load separately in the
  `metabase.test.data.sql-jdbc.load-data/do-insert!` method. See the `metabase.test.data.vertica` for an example of
  this.

- Connections are now created once and reused for much of test data loading. The second argument to
  `metabase.test.data.sql-jdbc.load-data/do-insert!` is now a `java.sql.Connection` instead of a `clojure.java.jdbc`
  spec.

- Similarly, `metabase.test.data.sql-jdbc.execute/execute-sql!` and helper functions like
  `metabase.test.data.sql-jdbc.execute/sequentially-execute-sql!` are now called with a `java.sql.Connection`
  instead of both a `DatabaseDefinition` and either `:server` or `:db` _context_; the appropriate connection type is
  created automatically and passed in the calling code. Update your method implementations and usages
  accordingly.

- Added method `metabase.test.data.interface/dataset-already-loaded?` to check if a test dataset has already been
  loaded. JDBC-based drivers have a default implementation that checks whether we can connect to the database; you
  may need to override this for drivers that don't actually physically create new databases in tests. You can check
  whether your JDBC-based driver works correctly using the default implementation by running the test
  `metabase.test.data.sql-jdbc-test/dataset-already-loaded?-test`.

- `metabase.test.data.sql.ddl/insert-rows-ddl-statements` has been renamed to
  `metabase.test.data.sql.ddl/insert-rows-dml-statements`, since `INSERT` is DML, not DDL. Please update your method
  implementations accordingly.

- The `:foreign-keys` driver feature has been removed. `:metadata/key-constraints` should be used for drivers that
  support foreign key relationships reporting during sync. Implicit joins now depend on the `:left-join` feature
  instead. The default value is true for `:sql` based drivers. All join features are now enabled for `:sql` based
  drivers by default. Previously, those depended on the `:foreign-keys` feature. If your driver supports `:left-join`,
  the test for remapping and implicit joins will be now executed.

- The`:parameterized-sql` driver feature has been added to distinguish drivers that don't support parametrized SQL in
  tests. Currently, this is disabled only for `:sparksql`.

- The test methods `metabase.test.data.interface/supports-time-type?` and
  `metabase.test.data.interface/supports-timestamptz-type?` have been removed and replaced by the features
  `:test/time-type` and `:test/timestamptz-type` respectively. If you implemented these methods, replace
  implementations with implementations of `metabase.driver/database-supports?` for your driver and the equivalent
  feature keyword instead.

- Drivers that use `metabase.driver.sql.query-processor/->honeysql` can implement
  `:metabase.driver.sql.query-processor/nfc-path` to include the nfc-path in the field identifier. So that record-like
  fields can be referenced with `<table>.<record>.<record-field>`. See `bigquery-cloud-sdk` for an example. Defaults to `nil` to indicate that the path should not be part of the identifier.

- `:test/dynamic-dataset-loading` feature has been added. It enables drivers to bail out of tests that require
  creation of new, not pre-loaded, dataset during test run time.

- The `:temporal/requires-default-unit` feature has been added. It should be false for most drivers, but it's necessary
  for a few (like the old, pre-JDBC Druid driver) to find all temporal field refs and put a `:temporal-unit :default` on them.
  That default setting was previously done for all drivers, but it introduced some downstream issues, so now only those
  drivers which need it can set the feature.

## Metabase 0.50.17

- Added method `metabase.driver/incorporate-auth-provider-details` for driver specific behavior required to
  incorporate response of an auth-provider into the DB details. In most cases this means setting the :password
  and/or :username based on the auth-provider and its response.

## Metabase 0.50.16

- `:type/fingerprinting-unsupported` has been added in the `metabase.types` namespace. Similar to
  `:type/field-values-unsupported` for field values scanning, it is used to determine whether a specific field
  should have its fingerprint computed or not. At the time of writing that logic is performed in
  `metabase.sync.analyze.fingerprint/fields-to-fingerprint-base-clause`.

- `:type/Large` has been also been added in the `metabase.types` namespace. It can be used by driver authors to
  signal that a specific field contains large enough values to skip fingerprinting or field values scanning. It
  can be used for other purposes as well in the future. Examples include Oracle CLOB or Postgres JSON columns.

## Metabase 0.50.0

- The Metabase `metabase.mbql.*` namespaces have been moved to `metabase.legacy-mbql.*`. You probably didn't need to
  use these namespaces in your driver, but if you did, please update them.

- The multimethod `metabase.driver/truncate!` has been added. This method is used to delete a table's rows in the most
  efficient way possible. This is currently only required for drivers that support the `:uploads` feature, and has
  a default implementation for JDBC-based drivers.

- New feature `:window-functions/cumulative` has been added. Drivers that implement this method are expected to
  implement the cumulative sum (`:cum-sum`) and cumulative count (`:cum-count`) aggregation clauses in their native
  query language. For non-SQL drivers (drivers not based on our `:sql` or `:sql-jdbc` drivers), this feature flag is
  set to `false` by default; the old (broken) post-processing implementations of cumulative aggregations will continue
  to be used. (See issues [#13634](https://github.com/metabase/metabase/issues/13634) and
  [#15118](https://github.com/metabase/metabase/issues/15118) for more information on why the old implementation is
  broken.)

  Non-SQL drivers should be updated to implement cumulative aggregations natively if possible.

  The SQL implementation uses `OVER (...)` expressions. It will automatically move `GROUP BY` expressions like
  `date_trunc()` into a `SUBSELECT` so fussy databases like BigQuery can reference plain column identifiers. The
  actual SQL generated will look something like

  ```sql
  SELECT
    created_at_month,
    sum(sum(total) OVER (ORDER BY created_at_month ROWS UNBOUNDED PRECEDING) AS cumulative_sum
  FROM (
    SELECT
      date_trunc('month', created_at) AS created_at_month,
      total
    FROM
      my_table
    ) source
  GROUP BY
    created_at_month
  ORDER BY
    created_at_month
  ```

  Non-SQL drivers can use
  `metabase.query-processor.util.transformations.nest-breakouts/nest-breakouts-in-stages-with-window-aggregation`
  if they want to leverage the same query transformation. See the default `:sql` implementation of
  `metabase.driver.sql.query-processor/preprocess` for an example of using this transformation when needed.

  You can run the new tests in `metabase.query-processor-test.cumulative-aggregation-test` to verify that your driver
  implementation is working correctly.

- `metabase.driver.common/class->base-type` no longer supports Joda Time classes. They have been deprecated since 2019.

- New feature `:window-functions/offset` has been added to signify that a driver supports the new MBQL `:offset`
  clause (equivalent of SQL `lead` and `lag` functions). This is enabled by default for `:sql` and `:sql-jdbc`-based
  drivers. Other drivers should add an implementation for this clause and enable the feature flag.

- `:type/field-values-unsupported` was added in `metabase.types` namespace. It is used in field values computation
  logic, to determine whether a specific field should have its field values computed or not. At the time of writing
  that is performed in `metabase.models.field-values/field-should-have-field-values?`. Deriving from it, driver
  developers have a way to opt out of field values computation for fields that are incompatible with the query used for
  computation. Example could be Druid's `COMPLEX<JSON>` database type fields. See the `:druid-jdbc` implementation
  of `sql-jdbc.sync/database-type->base-type` in the `metabase.driver.druid-jdbc` and derivations in the
  `metabase.types` namespace for an example.

- New feature `:metadata/key-constraints` has been added to signify that a driver supports defining and enforcing foreign
  key constraints at the schema level. This is a different, stronger condition than `:foreign-keys`. Some databases
  (Presto, Athena, etc.) support _querying_ over foreign key relationships (`:foreign-keys`) but do not track or enforce
  those relationships in the schema. Defaults to `true` in `:sql` and `:sql-jdbc` drivers; set to `false` in the
  first-party SparkSQL, Presto and Athena drivers.

- New feature `:connection/multiple-databases` has been added to indicate whether a _connection_ to this driver
  corresponds to multiple databases or just one. The default is `false`, where a connection specifies a single database.
  This is the common case for classic relational DBs like Postgres, and some cloud databases. In contrast, a driver like
  Athena sets this to `true` because it connects to an S3 bucket and treats each file within it as a database.

- New feature `:identifiers-with-spaces` has been added to indicate whether a driver supports identifiers like table or
  column names that contain a space character. Defaults to `false`.

- New feature `:uuid-type` has been added to indicate that this database can distinguish and filter against UUIDs.
  Only a few databases support native UUID types. The default is `false`.

## Metabase 0.49.22

- A new optional method `metabase.driver.sql/json-field-length` has been added. It should be implemented for all
  drivers that derive from `:sql` and support the `:nested-field-columns` feature. If implemented, Metabase will skip
  querying large JSON values during the "sync-fields" step that could otherwise slow down the inference of nested
  field columns and cause Metabase to run out of heap space.

## Metabase 0.49.9

- Another driver feature has been added: `upload-with-auto-pk`. It only affects drivers that support `uploads`, and
  is optional to support. Drivers support this feature by default, and can choose not to support it if there is no way
  to create a table with an auto-incrementing integer column. The driver can override the default using
  `driver/database-supports?`.

## Metabase 0.49.1

- Another driver feature has been added: `describe-fields`. If a driver opts-in to supporting this feature, The
  multimethod `metabase.driver/describe-fields` must be implemented, as a replacement for
  `metabase.driver/describe-table`.

- The multimethod `metabase.driver.sql-jdbc.sync.describe-table/describe-fields-sql` has been added. The method needs
  to be implemented if the driver supports `describe-fields` and you want to use the default JDBC implementation of
  `metabase.driver/describe-fields`.

## Metabase 0.49.0

- The multimethod `metabase.driver/describe-table-fks` has been deprecated in favor of `metabase.driver/describe-fks`.
  `metabase.driver/describe-table-fks` will be removed in 0.52.0.

- The multimethod `metabase.driver/describe-fks` has been added. The method needs to be implemented if the database
  supports the `:foreign-keys` and `:describe-fks` features. It replaces the `metabase.driver/describe-table-fks`
  method, which is now deprecated.

- The multimethod `metabase.driver.sql-jdbc.sync.describe-table/describe-fks-sql` has been added. The method needs
  to be implemented if you want to use the default JDBC implementation of `metabase.driver/describe-fks`.

- The multimethod `metabase.driver/alter-columns!` has been added. This method is used to alter a table's columns in the
  database. This is currently only required for drivers that support the `:uploads` feature, and has a default
  implementation for JDBC-based drivers.

- The multimethod `metabase.driver.sql-jdbc.sync.interface/alter-columns-sql` has been added. The method
  allows you to customize the query used by the default JDBC implementation of `metabase.driver/alter-columns!`.

- The multimethod `metabase.driver.sql-jdbc.sync.interface/current-user-table-privileges` has been added.
  JDBC-based drivers can implement this to improve the performance of the default SQL JDBC implementation of
  `metabase.driver/describe-database`. It needs to be implemented if the database supports the `:table-privileges`
  feature and the driver is JDBC-based.

- The multimethod `metabase.driver/create-table!` can take an additional optional map with an optional key `primary-key`.
  `metabase.driver/upload-type->database-type` must also be changed, so that if
  `:metabase.upload/auto-incrementing-int-pk` is provided as the `upload-type` argument, the function should return a
  type without the primary-key constraint included. See PR [#22166](https://github.com/metabase/metabase/pull/37505/)
  for more information. These changes only need to be implemented if the database supports the `:uploads` feature.

- The multimethod `metabase.driver/create-auto-pk-with-append-csv?` has been added. The method only needs to be
  implemented if the database supported the `:uploads` feature in 47 or earlier, and should return true if so.

- The multimethod `metabase.driver/add-columns!` has been added. This method is used to add columns to a table in the
  database. It only needs to be implemented if the database supported the `:uploads` feature in 47 or earlier.

- A new driver method has been added `metabase.driver/describe-table-indexes` along with a new feature `:index-info`.
  This method is used to get a set of column names that are indexed or are the first columns in a composite index.

- `metabase.util.honeysql-extensions`, deprecated in 0.46.0, has been removed. SQL-based drivers using Honey SQL 1
  are no longer supported. See 0.46.0 notes for more information.
  `metabase.driver.sql.query-processor/honey-sql-version` is now deprecated and no longer called. All drivers are
  assumed to use Honey SQL 2.

- The method `metabase.driver.sql.parameters.substitution/align-temporal-unit-with-param-type` is now deprecated.
  Use `metabase.driver.sql.parameters.substitution/align-temporal-unit-with-param-type-and-value` instead,
  which has access to `value` and therefore provides more flexibility for choosing the right conversion unit.

## Metabase 0.48.0

- The MBQL schema in `metabase.mbql.schema` now uses [Malli](https://github.com/metosin/malli) instead of
  [Schema](https://github.com/plumatic/schema). If you were using this namespace in combination with Schema, you'll
  want to update your code to use Malli instead.

- Another driver feature has been added: `:table-privileges`. This feature signals whether we can store
  the table-level privileges for the database on database sync.

- The multimethod `metabase.driver/current-user-table-privileges` has been added. This method is used to get
  the set of privileges the database connection's current user has. It needs to be implemented if the database
  supports the `:table-privileges` feature.

- The following functions in `metabase.query-processor.store` (`qp.store`) are now deprecated

  - `qp.store/database`
  - `qp.store/table`
  - `qp.store/field`

  Update usages of these to the corresponding functions in `metabase.lib.metadata` (`lib.metadata`):

  ```clj
  (qp.store/database)       => (lib.metadata/database (qp.store/metadata-provider))
  (qp.store/table table-id) => (lib.metadata/table (qp.store/metadata-provider) table-id)
  (qp.store/field field-id) => (lib.metadata/field (qp.store/metadata-provider) field-id)
  ```

  Note that the new methods return keys as `kebab-case` rather than `snake_case`.

- Similarly, drivers should NOT access the application database directly (via `toucan` functions or otherwise); use
  `lib.metadata` functions instead. This access may be blocked in a future release.

- SQL drivers that implement `metabase.driver.sql.query-processor/->honeysql` for
  `metabase.models.table/Table`/`:model/Table` should be updated to implement it for `:metadata/table` instead. As
  with the changes above, the main difference is that the new metadata maps use `kebab-case` keys rather than
  `snake_case` keys.

* `metabase.driver.sql.query-processor/cast-field-if-needed` now expects a `kebab-case`d field as returned by
  `lib.metadata/field`.

- `metabase.query-processor.store/fetch-and-store-database!`,
  `metabase.query-processor.store/fetch-and-store-tables!`, and
  `metabase.query-processor.store/fetch-and-store-fields!` have been removed. Things are now fetched automatically as
  needed and these calls are no longer necessary.

- `metabase.models.field/json-field?` has been removed, use `metabase.lib.field/json-field?` instead. Note that the
  new function takes a Field as returned by `lib.metadata/field`, i.e. a `kebab-case` map.

- Tests should try to avoid using any of the `with-temp` helpers or application database objects; instead, use the
  metadata functions above and the helper _metadata providers_ in `metabase.lib`, `metabase.lib.test-util`, and
  `metabase.query-processor.test-util` for mocking them, such as `mock-metadata-provider`,
  `metabase-provider-with-cards-for-queries`, `remap-metadata-provider`, and `merged-mock-metadata-provider`.

- `metabase.query-processor.util.add-alias-info/field-reference` is now deprecated. If your driver implemented it,
  implement `metabase.query-processor.util.add-alias-info/field-reference-mlv2` instead. The only difference between
  the two is that the latter is passed Field metadata with `kebab-case` keys while the former is passed legacy
  metadata with `snake_case` keys.

- `metabase.driver/current-db-time`, deprecated in 0.34, and related methods and helper functions, have been removed.
  Implement `metabase.driver/db-default-timezone` instead.

- `metabase.driver.sql-jdbc.sync.interface/db-default-timezone`, a helper for writing
  `metabase.driver/db-default-timezone` implementations for JDBC-based drivers, has been deprecated, and will be
  removed in 0.51.0 or later. You can easily implement `metabase.driver/db-default-timezone` directly, and use
  `metabase.driver.sql-jdbc.execute/do-with-connection-with-options` to get a `java.sql.Connection` for a Database.

- Added a new multimethod `metabase.driver.sql.parameters.substitution/align-temporal-unit-with-param-type`, which returns
  a suitable temporal unit conversion keyword for `field`, `param-type` and the given driver. The resulting keyword
  will be used to call the corresponding `metabase.driver.sql.query-processor/date` implementation to convert the `field`.
  Returns `nil` if the conversion is not necessary for this `field` and `param-type` combination.

- The multimethod `metabase.driver.sql-jdbc.execute/inject-remark` has been added. It allows JDBC-based drivers to
  override the default behavior of how SQL query remarks are added to queries (prepending them as a comment).

- The arity of multimethod `metabase.driver.sql-jdbc.sync.interface/fallback-metadata-query` has been updated from 3 to 4,
  it now takes an additional `db` argument. The new function arguments are: `[driver db-name-or-nil schema table]`.

## Metabase 0.47.0

- A new driver feature has been added: `:schemas`. This feature signals whether the database organizes tables in
  schemas (also known as namespaces) or not. Most databases have schemas so this feature is on by default.
  An implementation of the multimethod `metabase.driver/database-supports?` for `:schemas` is required only if the
  database doesn't store tables in schemas.

- Another driver feature has been added: `:uploads`. The `:uploads` feature signals whether the database supports
  uploading CSV files to tables in the database. To support the uploads feature, implement the following new
  multimethods: `metabase.driver/create-table!` (creates a table), `metabase.driver/drop-table!` (drops
  a table), and `metabase.driver/insert-into!` (inserts values into a table).

- The multimethod `metabase.driver/syncable-schemas` has been added. This method is used to list schemas to upload
  CSVs to, and it should include all schemas that can be synced. Currently it only needs to be implemented
  if the database has schema, and the database supports the `:uploads` feature.

- The multimethod `metabase.driver/supports?` has been deprecated in favor of `metabase.driver/database-supports?`.
  The existing default implementation of `database-supports?` currently calls `supports?`, but it will be removed in
  0.50.0.

- `metabase.driver.sql-jdbc.execute/connection-with-timezone` has been marked deprecated and is scheduled for removal
  in Metabase 0.50.0. The new method `metabase.driver.sql-jdbc.execute/do-with-connection-with-options` replaces it.
  Migration to the new method is straightforward. See PR [#22166](https://github.com/metabase/metabase/pull/22166) for
  more information. You should use `metabase.driver.sql-jdbc.execute/do-with-connection-with-options` instead of
  `clojure.java.jdbc/with-db-connection` or `clojure.java.jdbc/get-connection` going forward.

- The multimethods `set-role!`, `set-role-statement`, and `default-database-role` have been added. These methods are
  used to enable connection impersonation, which is a new feature added in 0.47.0. Connection impersonation allows users
  to be assigned to specific database roles which are set before any queries are executed, so that access to tables can
  be restricted at the database level instead of (or in conjunction with) Metabase's built-in permissions system.

- The multimethod `metabase.driver.sql-jdbc.sync.describe-table/get-table-pks` is changed to return a vector instead
  of a set.

- The function `metabase.query-processor.timezone/report-timezone-id-if-supported` has been updated to take an additional
  `database` argument for the arity which previously had one argument. This function might be used in the implementation
  of a driver's multimethods.

- `metabase.driver/prettify-native-form` was added to enable driver developers to use native form formatting
  specific to their driver. For details see the PR [#34991](https://github.com/metabase/metabase/pull/34991).

## Metabase 0.46.0

- The process for building a driver has changed slightly in Metabase 0.46.0. Your build command should now look
  something like this:

  ```sh
  # Example for building the driver with bash or similar

  # switch to the local checkout of the Metabase repo
  cd /path/to/metabase/repo

  # get absolute path to the driver project directory
  DRIVER_PATH=`readlink -f ~/sudoku-driver`

  # Build driver. See explanation in sample Sudoku driver README
  clojure \
    -Sdeps "{:aliases {:sudoku {:extra-deps {com.metabase/sudoku-driver {:local/root \"$DRIVER_PATH\"}}}}}"  \
    -X:build:sudoku \
    build-drivers.build-driver/build-driver! \
    "{:driver :sudoku, :project-dir \"$DRIVER_PATH\", :target-dir \"$DRIVER_PATH/target\"}"
  ```

  Take a look at our [build instructions for the sample Sudoku
  driver](https://github.com/metabase/sudoku-driver#build-it-updated-for-build-script-changes-in-metabase-0460)
  for an explanation of the command.

  Note that while this command itself is quite a lot to type, you no longer need to specify a `:build` alias in your
  driver's `deps.edn` file.

  Please upvote https://ask.clojure.org/index.php/7843/allow-specifying-aliases-coordinates-that-point-projects ,
  which will allow us to simplify the driver build command in the future.

- The multimethod `metabase.driver/table-rows-sample` has been added. This method is used in situations where Metabase
  needs a limited sample from a table, like when fingerprinting. The default implementation defined in the
  `metabase.db.metadata-queries` namespace runs an MBQL query using the regular query processor to produce the sample
  rows. This is good enough in most cases, so this multimethod should not be implemented unless really
  necessary. Currently, the only case when a special implementation is used is for BigQuery, which does not respect
  limit clauses.

- The multimethod `metabase.driver.sql.query-processor/datetime-diff` has been added. This method is used by
  implementations of `->honeysql` for the `:datetime-diff` clause. It is recommended to implement this if you want to
  use the default SQL implementation of `->honeysql` for the `:datetime-diff`, which includes validation of argument
  types across all units.

- The multimethod `metabase.query-processor.util.add-alias-info/field-reference` has been added. This method is used
  to produce a reference to a field by the `add-alias-info` middleware. (Note that this middleware is optional,
  currently it is only used by the SQL and MongoDB drivers.) The default implementation returns the name of the field
  instance. It should be overridden if just the name is not a valid reference. For example, MongoDB supports
  nested documents and references to nested fields should contain the whole path. See the namespace
  `metabase.driver.mongo.query-processor` for an alternative implementation.

- The multimethod `metabase.driver.sql-jdbc.sync.interface/syncable-schemas` (aliased as
  `metabase.driver.sql-jdbc.sync/syncable-schemas`), which was deprecated in 0.43.0, has been removed. Implement
  `metabase.driver.sql-jdbc.sync.interface/filtered-syncable-schemas` instead. See 0.43.0 notes below for more
  details.

- The multimethod `metabase.driver/format-custom-field-name`, which was deprecated in 0.42.0, has been removed.
  Implement `metabase.driver/escape-alias` instead. See 0.42.0 notes below for more information.

- The multimethod `metabase.driver.sql-jdbc.execute/read-column`, which was deprecated in 0.35.0, has been removed.
  Implement `metabase.driver.sql-jdbc.execute/read-column-thunk` instead. See 0.35.0 notes below for more information.

### Honey SQL 2

The following only applies to SQL drivers; you can ignore it for non-SQL drivers.

Prior to Metabase 0.46.0, SQL drivers used Honey SQL 1 as an intermediate target when compiling queries. In 0.46.0 we
have begun the process of migrating to Honey SQL 2 as our new intermediate target.

We plan to continue to support use of Honey SQL 1 until Metabase 0.49.0. Please be sure to migrate your drivers before
then.

In Metabase 0.46.x, 0.47.x, and 0.48.x, you can specify which version of Honey SQL your driver should use by
implementing the `metabase.driver.sql.query-processor/honey-sql-version` multimethod:

```clj
(require '[metabase.driver.sql.query-processor :as sql.qp])

;;; use Honey SQL 2 for :my-driver
(defmethod sql.qp/honey-sql-version :my-driver
  [_driver]
  2)
```

This method must return either `1` or `2`. Currently, the default implementation returns `1`. Effectively this means
you currently have to opt-in to Honey SQL 2 compilation. It's a good idea to do this sooner rather than later so your
driver is prepared for 0.49.0 well in advance.

In Metabase 0.47.x or 0.48.x we will likely change the default Honey SQL version to `2` to ensure everyone is aware of
the upcoming breaking changes in 0.49.0 and give them one or two release cycles to update their drivers to target
Honey SQL 2. You will still be able to opt-in to using Honey SQL 1 until 0.49.0 by implementing
`sql.qp/honey-sql-version` and returning `1`.

#### What You Need to Change

Our Honey SQL utility namespace, `metabase.util.honeysql-extensions`, commonly aliased as `hx`, has been updated to
generate forms appropriate for either Honey SQL 1 or Honey SQL 2. This is done automatically based on your driver's
`honey-sql-version`. `metabase.driver.sql.query-processor` itself also supports both targets in the same way.

The actual changes you will need to make to your driver code will probably be fairly small. The most important things
to note when porting your driver:

1. Avoid use of things from Honey SQL 1 namespaces like `honeysql.core` or `honeysql.format`. If you must, use Honey
   SQL `honey.sql` instead; you may not need either.

2. While you can continue to use `metabase.util.honeysql-extensions` in the short term, since it can target either
   version of Honey SQL, we will probably remove this namespace at some point in the future. Update your code to use
   `metabase.util.honey-sql-2` instead. The namespaces implement an almost identical set of helper functions, so all
   you should need to switch is which one you `:require` in your `ns` form.

3. `honeysql.core/call` no longer exists; instead of a form like `(hsql/call :my_function 1 2)`, you simply return a
   plain vector like `[:my_function 1 2]`. `(hsql/raw "x")` is now`[:raw "x"]`. New handlers can be registered with
   Honey SQL 2 with `honey.sql/register-fn!`. There is no equivalent of the Honey SQL 1 `honeysql.format./ToSql`
   protocol, so you should no longer define one-off types to implement custom SQL compilation rules. Use
   `honey.sql/register-fn!` instead.

4. In Honey SQL 1 you were able to register functions to a more limited extent by implementing the multimethod
   `honeysql.format/fn-handler`. Metabase registered the functions `:extract`, `:distinct-count`, and
   `:percentile-cont` in this way. For Honey SQL 2, we've registered these functions as qualified keywords in the
   `metabase.util.honey-sql-2` namespace, to prevent confusion as to where they're defined. Thus you'll need to update
   the keyword if you're using these functions.

   ```clj
   ;;; Honey SQL 1
   (hsql/call :distinct-count expr)
   ```

   becomes

   ```clj
   ;;; Honey SQL 2
   (require '[metabase.util.honey-sql-2 :as h2x])

   [::h2x/distinct-count expr]
   ```

5. Because custom expressions are now just plain vectors like `[:my_function 1]`, you may need to wrap expressions in
   an additional vector if they appear inside `:select`, `:from`, or other places where a vector could be interpreted
   as `[expression alias]`. e.g.

   ```clj
   ;; Honey SQL 1
   (honeysql.core/format {:select [[:my_function 1]]})
   ;; => ["SELECT my_function AS 1"]

   ;; Honey SQL 2
   ;;
   ;; WRONG
   (honey.sql/format {:select [[:my_function 1]]})
   ;; => ["SELECT my_function AS ?" 1]

   ;; CORRECT
   (honey.sql/format {:select [[[:my_function 1]]]})
   ;; => ["SELECT MY_FUNCTION(?)" 1]
   ```

   The SQL query processor does this automatically for forms it generates, so you only need to worry about this if
   you're overriding the way it generates `:select` or other top-level clauses.

6. Numbers are parameterized by default, e.g. `{:select [1]}` becomes `SELECT ?` rather than `SELECT 1`. You can use
   `:inline` to force the SQL to be generated inline instead: `{:select [[[:inline 1]]]}` becomes `SELECT 1`. Numbers
   generated by the SQL query processor code should automatically be inlined, but you may need to make sure any
   numbers you generate are wrapped in `:inline` if they can end up as expressions inside a `GROUP BY` clause. Some
   databases can recognize expressions as being the same thing only when they are _not_ parameterized:

   ```sql
   -- This is okay
   SELECT x + 1
   FROM table
   GROUP BY x + 1

   -- Bad: DB doesn't know whether the two x + ? expressions are the same thing
   SELECT x + ?
   FROM table
   GROUP BY x + ?
   ```

Exercise caution when `:inline`ing things -- take care not to use it on untrusted strings or other avenues for SQL
injection. Only inlining things that are a `number?` is a safe bet.

Please read [Differences between Honey SQL 1.x and
2.x](https://github.com/seancorfield/honeysql/blob/develop/doc/differences-from-1-x.md) for more information on the
differences between the library versions.

#### Breaking Changes in 0.46.0 related to the Honey SQL 2 transition

**Note: we expect these breaking changes to be fixed before 0.46.0 ships. This will be updated if they are.**

The classes `metabase.util.honeysql_extensions.Identifier` and `metabase.util.honeysql_extensions.TypedHoneySQLForm`
have been moved to `metabase.util.honey_sql_1.Identifier` and `metabase.util.honey_sql_1.TypedHoneySQLForm`,
respectively. On the off chance that your driver is directly referencing these class names, you may need to update things
to use the new class names.

Similarly, `metabase.util.honeysql-extensions/->AtTimeZone` has been removed; use
`metabase.util.honeysql-extensions/at-time-zone` instead.

## Metabase 0.45.0

- `metabase.driver.sql-jdbc.connection/details->connection-spec-for-testing-connection` has been removed in Metabase
  0.45.0, because it leaked SSH tunnels. See [#24445](https://github.com/metabase/metabase/issues/24445). If you are
  using this function, please update your code to use
  `metabase.driver.sql-jdbc.connection/with-connection-spec-for-testing-connection` instead, which properly cleans up
  after itself.

### New methods

- `metabase.driver.sql-jdbc.sync.describe-table-fields` has been added. Implement this method if you want to override
  the default behavior for fetching field metadata (such as types) for a table.

- `metabase.driver.sql-jdbc.sync.describe-table/get-table-pks` has been added. This method is used to get a set of pks
  given a table.

- `->honeysql [<driver> :convert-timezone]` has been added. Implement this method if you want your driver to support
  the `convertTimezone` expression. This method takes 2 or 3 arguments and returns a `timestamp without time zone` column.

## Metabase 0.43.0

- The `:expressions` map in an MBQL query now uses strings as keys rather than keywords (see
  [#14647](https://github.com/metabase/metabase/issues/14647)). You only need to be concerned with this if you are
  accessing or manipulating this map directly. Drivers deriving from `:sql` implementing `->honeysql` for `[<driver> :expression]` may need to be updated. A utility function, `metabase.mbql.util/expression-with-name`, has been
  available since at least Metabase 0.35.0 and handles both types of keys. It is highly recommended that you use this
  function rather than accessing `:expressions` directly, as doing so can make your driver compatible with both 0.42.0
  and with 0.43.0 and newer.

- There is now a `describe-nested-field-columns` method under `sql-jdbc.sync` namespace which returns an instance of
  NestedFCMetadata. This is in order to allow JSON columns in Postgres and eventually other DB's which are usually
  ordinary RDBMS's but then sometimes they have a denormalized column with JSON or some other semantics. Given a table
  with denormalized columns which have nested field semantics (so, typed sub-fields which are still denormalized but
  stable in type between rows), return value should be a NestedFCMetadata, a map of flattened key paths to the
  detected sub-field. Field detection in syncing will then be enriched with those nested types. This is materially
  different from the way we do it for mongo because every kind of JSON column is different, but it's going to run
  every sync so it can't be too slow, even on enormous tables and enormous denormalized columns on those enormous tables.

## Metabase 0.42.0

Changes in Metabase 0.42.0 affect drivers that derive from `:sql` (including `:sql-jdbc`).
Non-SQL drivers likely will require no changes.

0.42.0 introduces several significant changes to the way the SQL query processor compiles and determines aliases for
MBQL `:field` clauses. For more background, see pull request
[#19384](https://github.com/metabase/metabase/pull/19384).

If you were manipulating Field or Table aliases, we consolidated a lot of overlapping vars and methods, which means you may need to delete deprecated method implementations.

### Significant changes

- The `metabase.driver.sql.query-processor/->honeysql` method for Field instances, e.g.

  ```clj
  (defmethod sql.qp/->honeysql [:my-driver (class Field)]
    [driver field]
    ...)
  ```

  is no longer invoked. All compilation is now handled by the MBQL `:field` clause method, e.g.

  ```clj
  (defmethod sql.qp/->honeysql [:my-driver :field]
    [driver field-clause]
    ...)
  ```

  If you were doing something special here, you'll need to move that special logic into `[<driver> :field]` instead.
  (You may no longer need this special logic, however -- see below.)

- `:field`, `:expression`, and `:aggregation-options` clauses now contain information about what aliases you should
  use to refer to them on both the left-hand side and right-hand side of SQL `AS` or elsewhere in a query. See PR
  [#19610](https://github.com/metabase/metabase/pull/19610) for a detailed discussion about the new information,
  hereafter referred to as the /[#19610 information](https://github.com/metabase/metabase/pull/19610)/.

- If you have a custom implementation of `->honeysql` for `:field` or `(class Field)`: `->honeysql` methods for `:field` should use or replace the
  [#19610 information](https://github.com/metabase/metabase/pull/19610) rather than attempting to determine or
  override it in some other fashion.

### New methods

- `metabase.driver/escape-alias` (moved from `metabase.driver.sql.query-processor/escape-alias`, which was introduced
  in 0.41.0) is now used to generate the [#19610 information](https://github.com/metabase/metabase/pull/19610) and
  used consistently across the SQL QP code. If you need to transform generated Field aliases for any reason (such as
  escaping disallowed characters), implement this method.

- `metabase.driver.sql-jdbc.sync.interface/filtered-syncable-schemas` has been added, and will eventually replace
  `metabase.driver.sql-jdbc.sync.interface/syncable-schemas`. It serves a similar purpose, except that it's also
  passed the inclusion and exclusion patterns (ex: `auth*,data*`) to further filter schemas that will be synced.

### Deprecated methods and vars

The following methods and vars are slated for removal in Metabase 0.45.0 unless otherwise noted.

- `metabase.driver/format-custom-field-name` is now unused. Implement `metabase.driver/escape-alias` instead.

- `metabase.driver.sql.query-processor/escape-alias` has been renamed to `metabase.driver/escape-alias`. Everything
  else is the same.

- `metabase.driver.sql.query-processor/field-clause->alias` no longer uses the optional parameter `unique-name-fn`.
  Aliases are now made unique automatically, after escaping them; implement `metabase.driver/escape-alias` if you need
  to do something special before they are made unique. (Unique aliases are also escaped a second time if you need to
  do something /really/ special.)

- `metabase.driver.sql.query-processor/field->alias`, which was deprecated in 0.41.0, is now unused in 0.42.0.
  Implementing this method no longer has any effect. Implement `metabase.driver/escape-alias` instead if you need to
  do something special; use the [#19610 information](https://github.com/metabase/metabase/pull/19610) if you need to escape the alias
  for one reason or another. This method is still slated for removal in Metabase 0.44.0.

- `metabase.driver.sql.query-processor/*field-options*` is now unused and is no longer bound automatically. If you need field options for some reason, see our SQL Server driver for an example on how to create it.

- `metabase.driver.sql.query-processor/*table-alias*` is now unused and is no longer bound automatically. Use or
  override `:metabase.query-processor.util.add-alias-info/source-table` from the [#19610
  information](https://github.com/metabase/metabase/pull/19610) instead.

- `metabase.driver.sql.query-processor/*source-query*` is now unused and is no longer bound automatically. Use
  `metabase.driver.sql.query-processor/*inner-query*` instead, which is always bound, even if we aren't inside of a
  source query.

- `metabase.driver.sql.query-processor/field->identifier` is now unused. Implementing this method should no longer be
  necessary under any circumstances. Override `->honeysql` for `[<driver> :field]` and manipulate the [#19610
  information](https://github.com/metabase/metabase/pull/19610) if you need to do something special here.

- `metabase.driver.sql.query-processor/prefix-field-alias` is no longer used. Previously, it was made available to
  give drivers a chance to escape automatically generated aliases for joined Fields. This is no longer necessary,
  because `metabase.driver/escape-alias` is called on automatically generated aliases. Implement
  `metabase.driver/escape-alias` if you need to do something special.
- `metabase.driver.sql-jdbc.sync.interface/syncable-schemas` has been deprecated in favor of
  `metabase.driver.sql-jdbc.sync.interface/filtered-syncable-schemas` (see above). The existing default implementation
  of `syncable-schemas` currently calls `filtered-syncable-schemas` (with `nil` filters, i.e. the filtering operation
  is actually a no-op), but it will eventually be removed.

#### Removed Methods and Vars

- `metabase.mbql.schema/DatetimeFieldUnit`, deprecated in 0.39.0, is now removed.

## Older versions

Changes before 0.42.0 were tracked in the GitHub wiki, which is no longer available.
