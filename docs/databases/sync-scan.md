---
title: Syncing and scanning databases
summary: Learn how Metabase stays in sync with your database by running periodic queries to update metadata, sample field values, and compute stats.
---

# Syncing and scanning databases

Metabase periodically runs different types of queries on your data warehouse to stay up to date with your database's metadata. Knowing information about your data helps Metabase do things like display the right chart for the results automatically and populate dropdown menus in filter widgets.

- [Sync database schema](#how-database-syncs-work): grabs database schema, table structures, fields, constraints (primary and foreign keys), and deactivates deleted tables.
- [Scan field values](#how-database-scans-work): caches distinct column values to populate filter dropdown menus. Metabase doesn't store _complete_ tables from your database.
- [Fingerprinting](#how-database-fingerprinting-works): samples about 10,000 rows of the table to compute statistics for each field in the sample depending on their type, notably: distinct values count, % of null values (all field types), average, min, max, and quartiles (numeric types).

## Initial sync, scan, and fingerprinting

When Metabase first connects to your database, it performs a [sync](#how-database-syncs-work) to determine the metadata of the columns in your tables. Metabase then [fingerprints](#how-database-fingerprinting-works) those columns, and uses their names and fingerprints to assign [semantic types](../data-modeling/metadata/semantic-types.md).

The first sync doesn't scan field values. Metabase scans a field the first time someone uses it in a filter with a dropdown list.

To follow the progress of these queries, click the **grid** icon, go to _Monitor > Background tasks_, and filter by the various sync tasks.

Once the queries are done running, you can view and edit the synced metadata from **Admin** > **Table Metadata**. For more info, see [editing metadata](../data-modeling/metadata/metadata-editing.md).

## Choose when syncs and scans happen

By default, Metabase does a lightweight hourly sync and an intensive daily scan of field values. If you have a large database, you might want to choose when syncs and scans happen.

1. Click on the **grid icon**.
2. Select **Admin**.
3. Go to **Databases**.
4. Select your database.
5. In the **Connection and sync** section, click on **Edit connection details**.
6. Expand **Show advanced options**.
7. Toggle **Choose when syncs and scans happen**.

From there, you can set schedules for syncs and scans.

### Database syncing

Options include:

- The frequency of the [sync](#how-database-syncs-work): hourly (default) or daily.
- The time to run the sync, in the timezone of the server where your Metabase app is running.

### Scanning for filter values

Scans only include "active fields": fields with cached values that people have used in a filter within the past 14 days. When someone uses an inactive field in a filter, Metabase gets that field's values from your database, and includes the field in later scans.

Options include:

- **Regularly, on a schedule** allows you to run [scan queries](#how-database-scans-work) at a frequency that matches the rate of change to your database. The time is set in the timezone of the server where your Metabase app is running. This is the best option for a small database or tables with distinct values that get updated often.
- **Only when adding a new filter widget** is a great option if you want scan queries to run on demand. Turning this option **ON** means that Metabase will only scan and cache the values of the field(s) that are used when someone adds a new filter widget to a dashboard or SQL question (i.e., they add a parameter to their SQL query).
- **Never, I'll do this manually if I need to** is an option for databases that are either prohibitively large or which never have new values added. Use the [Re-scan field values](#manually-scanning-column-values) button to run a manual scan and bring your filter values up to date.

If you pick **Only when adding a new filter widget** or **Never, I'll do this manually if I need to**, Metabase also stops [fingerprinting](#how-database-fingerprinting-works) on a schedule. To fingerprint new columns, [sync the database manually](#manually-syncing-tables-and-columns).

Regardless of which option you pick, if you [set a field to use a dropdown list in filter widgets](../data-modeling/metadata/metadata-editing.md#filtering), Metabase will need to get values for that dropdown. Whenever someone uses that filter widget, Metabase first looks for cached values to populate that dropdown. If the field has no cached values, or no one has used them in the past 14 days, Metabase re-scans the field. The 14 days count from the last time someone used the values, not from the last scan. So if you turn off scheduled scans, a filter that people use often can keep showing old values until you re-scan the field.

## Manually syncing tables and columns

1. Go to **Admin** > **Databases** > your database.
2. Click **Sync database schema**.

Metabase syncs the database, then [fingerprints](#how-database-fingerprinting-works) any columns that need it.

## Manually scanning column values

To update the cached values for a table's [active fields](#scanning-for-filter-values):

1. Go to **Admin** > **Table Metadata** > your database.
2. Select the table that you want to bring up to date with your database.
3. Click **Sync options**.
4. Click **Re-scan table**.

Re-scanning a table, or a whole database with **Re-scan field values**, skips fields that have no cached values and fields that no one has used in the past 14 days. To scan one of those fields, re-scan the field itself.

To scan values from a specific column:

1. Go to **Admin** > **Table Metadata** > your database.
2. Select the table.
3. Find the column you want to bring up to date with your database.
4. Click **Field values** in the panel for that column.
5. Click **Re-scan field**.

## Clearing cached values for a table or field

To clear the [scanned field values for a table](#syncing-and-scanning-databases):

1. Go to **Admin** > **Table Metadata**.
2. Select the database and table.
3. Click **Sync options**.
4. Click **Discard cached field values**.

You can also tell Metabase to forget the cached values for individual fields by selecting the field, clicking **Field values**, and then clicking **Discard cached field values**.

## Disabling syncing and scanning for specific tables

To prevent Metabase from running syncs and scans against a specific table, change the [table visibility](../data-modeling/metadata/metadata-editing.md#table-visibility) to **Hidden**:

1. Go to **Admin** > **Table Metadata** > your database.
2. Hover over the table name in the sidebar.
3. Click the **eye** icon.

> Hiding a table will also prevent it from showing up in the [query builder](../questions/query-builder/editor.md) and [data reference](../exploration-and-organization/data-model-reference.md). People can still query hidden tables from the [SQL editor](../questions/native-editor/writing-sql.md).

## Syncing and scanning using the API

Metabase syncs and scans regularly, but if the database administrator has just changed the database schema, or if a lot of data is added automatically at specific times, you may want to write a script that uses the [Metabase API](../api.html) to force a sync or scan. The API provides two ways to initiate a sync or scan of a database:

### Sync or scan the database

You can use these endpoints by authenticating with a user ID and passing a session token in the header of your request.

- **Sync database schema**: `/api/database/{id}/sync_schema`
- **Re-scan field values**: `/api/database/{id}/rescan_values`

### Sync a single table

- `/api/notify/db/{id}` to tell Metabase to sync a database, or optionally a specific table. By default, Metabase also fingerprints and scans. To only sync the schema, include `"scan": "schema"` in the request body.
- `/api/notify/db/{id}/new-table` to sync a new table, without syncing the whole database. Requires `schema_name` and `table_name`.

To use this endpoint, you must pass a string via the [`MB_API_KEY`](../configuring-metabase/environment-variables.md#mb_api_key) environment variable. This string is distinct from Metabase's [API keys](../authentication/api-keys.md).

We created the `notify` endpoint so that people could tell their Metabase to sync after an [ETL operation](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/etl-landscape) finishes.

See our [API docs](../api.html).

## How database syncs work

A Metabase **sync** gets a list of updated table and view names, column names, and column data types from your database. Metabase reads this metadata from your database's system catalog or through its driver, so the queries depend on your database.

Metabase only syncs the tables that its database user can read. For some databases, Metabase checks each table by running a query that returns no rows:

```sql
SELECT
    TRUE
FROM
    "your_schema"."your_table_or_view"
WHERE
    1 <> 1
LIMIT 0
```

By default, Metabase syncs your database during setup and again every hour. Syncs are fast with most relational databases but can be slower with MongoDB and some [community-built database drivers](../developers-guide/community-drivers.md).

You can't turn off scheduled syncs for a single database. To stop all automatic syncs and scans in your Metabase, including the first sync of a new database, set the [`MB_DISABLE_AUTO_SYNC`](../configuring-metabase/environment-variables.md#mb_disable_auto_sync) environment variable to `true`. You can still sync a database manually.

Here's the kind of data that gets synced and why:

| What             | Why                                          |
| ---------------- | -------------------------------------------- |
| Table names      | Without tables, what are we even doing here? |
| Field names      | Without fields, same deal                    |
| Field data types | Querying and type handling                   |
| Primary keys     | Table display, detailed views, auto-joins    |
| Foreign keys     | Auto-joins and relationship visualization    |
| Descriptions     | Context for people and Metabot               |

Metabase sets the [semantic type](../data-modeling/metadata/semantic-types.md) of primary key columns to **Entity Key**. If a primary key column already has a semantic type, Metabase keeps it. To make that column an Entity Key, change its semantic type in [table metadata](../data-modeling/metadata/metadata-editing.md#semantic-type).

### Metabase fills in blank descriptions from your database

If you document your tables and columns in your database, Metabase can sync those descriptions, so you don't have to write them twice. Which descriptions sync depends on your database. For example:

- **BigQuery**: Descriptions of tables and columns, including nested fields.
- **PostgreSQL**: Comments on tables and columns, including the columns of materialized views.

Metabase only fills in descriptions that are blank in Metabase, so a sync won't overwrite descriptions that people [edit in Metabase](../data-modeling/metadata/metadata-editing.md#field-name-and-description). This also means that if you later change a description in your database, Metabase keeps the description it already has.

## How database scans work

A Metabase **scan** is a query that caches the column _values_ for filter dropdowns by getting up to 1,000 distinct values from each column. The query depends on your database, but for a single column it looks something like this:

```sql
SELECT
    "your_table_or_view"."column" AS "column"
FROM
    "your_schema"."your_table_or_view"
GROUP BY
    "your_table_or_view"."column"
LIMIT 1000
```

If a column has more than 1,000 distinct values, which values Metabase caches depends on your database.

For each column, Metabase stores up to 100,000 characters in total. So if your column has values with 1,000 characters each (like long descriptions), Metabase only caches 100 of them.

Cached column values are displayed in filter dropdown menus. If people type in the filter search box for values that aren't in the cached values, Metabase will run a query against your database to look for those values on the fly.

A scan is more intensive than a sync query, so by default it only runs once a day. If you [disable scans](#scanning-for-filter-values) entirely, you'll need to bring things up to date by running [manual scans](#manually-scanning-column-values).

To reduce the load on your database, scheduled scans only include [active fields](#scanning-for-filter-values).

Here's the kind of data that scans get and why:

| What                                | Why                                      |
| ----------------------------------- | ---------------------------------------- |
| Distinct values for category fields | Dropdown filter UI instead of text entry |
| Cached values for active fields     | Improves filter UI experience            |

Scans don't get the values for people whose data is restricted by row and column security, or for [linked filters](../dashboards/linked-filters.md). Metabase gets and caches those values when someone uses the filter.

## Periodically refingerprint tables

> Periodic refingerprinting will increase the load on your database.

By default, Metabase doesn't update a column's [fingerprint](#how-database-fingerprinting-works) when the column's data changes.

Turn this setting on if you want Metabase to refresh fingerprints with new samples of your data. Metabase refreshes about 1,000 fields at a time, after scheduled syncs that find no other columns to fingerprint:

1. Go to **Admin** > **Databases** > your database.
2. Click on **Edit connection details**.
3. Expand **Show advanced options**.
4. Turn on **Periodically refingerprint tables**.

## How database fingerprinting works

The fingerprinting query samples about 10,000 rows from a given table or view in your database:

```sql
SELECT
    "column_1",
    "column_2"
FROM
    "your_schema"."your_table_or_view"
LIMIT 10000
```

For large tables in PostgreSQL and SQL Server, Metabase can take a random sample instead of the first rows.

Metabase uses the results of this query to provide better suggestions in the Metabase UI (such as auto-binning).

To avoid putting strain on your database, Metabase skips columns that already have an up-to-date fingerprint. After a sync, Metabase only fingerprints:

- New columns
- Columns whose data type changed
- Columns whose fingerprints are outdated after a Metabase upgrade

To also refresh up-to-date fingerprints, turn on [Periodically refingerprint tables](#periodically-refingerprint-tables).

Here's the kind of data that fingerprinting gets and why:

| What                                                                 | Why                                         |
| -------------------------------------------------------------------- | ------------------------------------------- |
| Distinct value count                                                 | Determines field value caching strategy     |
| Min/max numeric values                                               | Binning in visualizations and range filters |
| Date range (min/max dates)                                           | Date filter defaults and timeline display   |
| Special type detection (URL, email, JSON, Geo data (like US States)) | Field rendering and filtering               |
| Null value ratio                                                     | Data quality assessment                     |
| Average and quartiles                                                | Visualization defaults                      |
| Text length metrics                                                  | Hide long text fields from UI               |

## Limits for tables with lots of fields

Metabase limits how many fields of each table it syncs, scans, and fingerprints, so that a very wide table, like a MongoDB collection with a large or changing schema, doesn't use up Metabase's memory. Each limit defaults to 10,000 fields per table. To change a limit, set its environment variable:

| Step           | Environment variable                                                                                                          | Fields over the limit                                                                                                               |
| -------------- | ----------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------- |
| Sync           | [`MB_SYNC_MAX_FIELDS_PER_TABLE`](../configuring-metabase/environment-variables.md#mb_sync_max_fields_per_table)               | Metabase doesn't add them. If Metabase synced them before, it marks them inactive, like fields that you deleted from your database. |
| Scan           | [`MB_SCAN_MAX_FIELDS_PER_TABLE`](../configuring-metabase/environment-variables.md#mb_scan_max_fields_per_table)               | Metabase doesn't scan their values, including during a [manual scan of the table](#manually-scanning-column-values).                |
| Fingerprinting | [`MB_FINGERPRINT_MAX_FIELDS_PER_TABLE`](../configuring-metabase/environment-variables.md#mb_fingerprint_max_fields_per_table) | Metabase doesn't fingerprint them.                                                                                                  |

When a table has more fields than a limit, Metabase logs a warning with the table's name and the environment variable to raise.

The scan and fingerprinting limits keep the fields that Metabase added to the table first. Which fields the sync limit keeps depends on your database.

The scan limit counts only fields with the [visibility](../data-modeling/metadata/metadata-editing.md#field-visibility) **Everywhere**.

If you raise the scan or fingerprinting limit, Metabase loads more fields into memory at once during that step, and can run out of memory.

## Further reading

Metabase doesn't do any rate limiting during the sync and scan process. If your data appears to be missing or out of date, check out:

- [Can't see tables](../troubleshooting-guide/cant-see-tables.md).
- [Data in Metabase doesn't match my database](../troubleshooting-guide/sync-fingerprint-scan.md).
