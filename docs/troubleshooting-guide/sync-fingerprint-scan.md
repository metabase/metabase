---
title: Troubleshooting syncs, scans, and fingerprinting
summary: Fix missing tables, stale filter values, and wrong column types by understanding how syncing, scanning, and fingerprinting work.
---

# Troubleshooting syncs, scans, and fingerprinting

First, check if your data is outdated because of browser caching:

1. Clear your browser cache.
2. Refresh your Metabase page.
3. Open your Metabase page in an incognito window.

Once you've confirmed that you're looking at a non-cached view of your tables and columns, tag your database admin for help with troubleshooting:

- **Syncs**, if your tables or columns are missing, or your column data types are wrong.
- **Scans**, if your column _values_ are missing or wrong (for example, in your filter dropdown menus).
- **Fingerprinting**, if Metabase assigned the wrong semantic types, or histograms don't bin your data correctly.

## Syncing

1. If you are self-hosting Metabase, make sure your [Metabase instance](../installation-and-operation/upgrading-metabase.md) and any [community database drivers](../developers-guide/community-drivers.md) are up to date.
2. Go to _Monitor > Application logs_ to check the status of the sync.
3. Run a query against your database from the Metabase SQL editor to check for database connection or database privilege errors that aren't listed in the logs:

   ```sql
   SELECT
      *
   FROM
       "your_schema"."your_table_or_view"
   LIMIT 1
   ```

4. [Manually re-sync](../databases/sync-scan.md#manually-syncing-tables-and-columns) the table or view if needed.

### Special cases

If you've just set up a new database in Metabase, the initial sync query needs some time to kick off. If the sync hasn't started at all, try [Troubleshooting database connections](./db-connection.md).

If you're using MongoDB and you're not seeing all of your fields, those fields might not exist in the documents that Metabase samples during a sync: the first 500 and last 500 documents in each collection. For a workaround, see [fields missing from MongoDB collections](../databases/connections/mongodb.md#i-added-fields-to-my-database-but-dont-see-them-in-metabase).

**Explanation**

During a sync, Metabase reads table and column names from your database's system catalog or through its driver, so the queries depend on your database. For some databases, Metabase also checks whether it can read each table. That check should show up like this in your database's query execution table (using the [privileges](../databases/users-roles-privileges.md) for the database user in the database connection details):

```sql
SELECT
    TRUE
FROM
    "your_schema"."your_table_or_view"
WHERE
    1 <> 1
LIMIT 0
```

To sync, Metabase must:

- successfully connect to your database, and
- be [granted privileges](../databases/users-roles-privileges.md) to query that database.

If the [connection is failing](./db-connection.md) or the database privileges are wrong, Metabase can't sync your tables. If the first sync fails, Metabase has no columns to fingerprint or scan.

## Unfolding JSON columns with Object records

1. Go to _Admin > Databases_ and select your database.
2. Click **Edit connection details**.
3. Expand **Show advanced options**.
4. Turn off **Allow unfolding of JSON columns**.
5. Click **Save changes**.
6. Click **Sync database schema**.

**Explanation**

Metabase will try to unfold JSON and JSONB records during the sync process, which can take up a decent chunk of query execution time. If you have a lot of JSON records, try disabling the automatic unfolding option to pull the sync out of slow-motion. Remember that you can follow the status of the sync from _Monitor > Application logs_.

## Scanning

1. Go to **Admin** > **Table Metadata**.
2. Select the database and table.
3. Select the column you want to update, and click **Field values**.
4. Click **Discard cached field values**.
5. Click **Re-scan field**.
6. Go to _Monitor > Application logs_ to follow the status of the scan and debug errors from there.

### Special cases

If you've just connected a database, Metabase hasn't scanned any values yet. The first sync doesn't include a scan. Metabase scans a field the first time someone uses it in a filter with a dropdown list.

If you re-scanned a table or a whole database, but a field's values didn't change, re-scan the field itself. Table and database scans skip fields that have no cached values, and fields that no one has used in a filter in the past 14 days.

**Explanation**

Scan queries are run against your database to get up to 1,000 distinct values from each column. The query depends on your database, but for a single column it looks something like this:

```sql
SELECT
    "your_table_or_view"."column" AS "column"
FROM
    "your_schema"."your_table_or_view"
GROUP BY
    "your_table_or_view"."column"
LIMIT 1000
```

A failed scan is caused by a failed scan query---you can look at the logs to debug the query similar to other queries you'd run directly against your database.

When you [change a search box filter to a dropdown filter](../data-modeling/metadata/metadata-editing.md#changing-a-search-box-filter-to-a-dropdown-filter) in **Table Metadata**, Metabase scans that field the next time it needs the values. If you have a dropdown filter that isn't picking up all the values in a field, remember that Metabase only caches up to 1,000 unique values per field, and up to 100,000 characters in total. If you've got more than 1,000 unique values in a column, or a lot of text-heavy data (like long URLs or survey responses), you can:

- Use a search box filter for that field.
- Clean up the data further in your [ETL or ELT](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/etl-landscape) process.

## Fingerprinting

Metabase doesn't have a button for fingerprinting a column. What to do depends on the column:

- **New columns, or columns whose data type changed in your database**: [Sync the database manually](../databases/sync-scan.md#manually-syncing-tables-and-columns). Metabase fingerprints these columns after the sync.
- **Columns whose data changed**: Turn on [Periodically refingerprint tables](../databases/sync-scan.md#periodically-refingerprint-tables). Metabase refreshes fingerprints after scheduled syncs, about 1,000 fields at a time, so your column might not be in the first batch.
- **Columns that you want Metabase to treat as another data type**: [Cast the column](../data-modeling/metadata/metadata-editing.md#cast-to-a-specific-data-type). Metabase fingerprints a column again when casting changes its data type.

### Special cases

If you're waiting for Metabase to fingerprint a database that you just connected, make sure the initial sync has completed first. You can check the status from _Monitor > Application logs_.

If Metabase never fingerprints new columns on its own, check how the database [scans for filter values](../databases/sync-scan.md#scanning-for-filter-values). If you set your own schedules and pick an option other than **Regularly, on a schedule**, Metabase stops fingerprinting on a schedule too.

**Explanation**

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

If the sampled rows aren't representative of the data in a table (for example, if you've got sparse data with a lot of blanks or nulls), you could see issues such as:

- Incorrect [filter types](../questions/query-builder/filters.md#filter-types), such as a category when you want a calendar.
- Histogram visualizations that don't work (since Metabase needs a min and max value to generate the bins).

## Syncing or scanning is taking a long time

To speed up **syncs**:

- Restrict the privileges used to connect to the database so that Metabase only syncs a limited subset of schemas or tables.
- [Reduce the frequency of sync queries](../databases/sync-scan.md#database-syncing).

To speed up **scans**:

- [Reduce the frequency of scans, or disable scans entirely](../databases/sync-scan.md#scanning-for-filter-values).
- Reduce the number of columns being scanned by going to **Admin** > **Table Metadata** and setting **Filtering** to **Search box** or **Plain input box**.

**Explanation**

Syncs and scans are ultimately just two kinds of queries that are run against your database, so the speed of execution is limited by the number of queries that are run, the frequency of execution, the size of your data, and the amount of resources you've allocated to your database. Metabase gives you options to adjust the number and frequency of sync and scan queries, since unfortunately, we can't imbue your database with more power... (yet?)

## Related topics

- [Troubleshooting database connections](./db-connection.md).
- [Troubleshooting filters](./filters.md).
- [How syncs and scans work](../databases/sync-scan.md#how-database-syncs-work).

## Are you still stuck?

If you can't solve your problem using the troubleshooting guides:

- Search or ask the [Metabase community](https://discourse.metabase.com/).
- Search for [known bugs or limitations](./known-issues.md).
