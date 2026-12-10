---
title: ClickHouse
description: Learn how to connect Metabase to your ClickHouse database, including supported versions, the built-in driver, a read-only user, connection settings, database selection, and SSL configuration.
---

# ClickHouse

To add a database connection, click the **grid** icon in the top right, and navigate to **Admin** > **Databases** > **Add a database**.

You can edit these settings at any time. Just remember to save your changes.

## Supported versions

Metabase supports ClickHouse 23.3 and later, on ClickHouse Cloud and on self-managed ClickHouse. [Impersonation](../../permissions/impersonation.md) requires ClickHouse 24.4 or later.

If you set a [report time zone](../../configuring-metabase/localization.md#set-default-instance-report-timezone) in Metabase, use ClickHouse 23.6 or later. Metabase sends the `session_timezone` setting with each query, and ClickHouse added that setting in 23.6.

The ClickHouse driver is included with Metabase as of version 54.1, so you don't need to download or install a driver. Metabase maintains the driver in the [metabase/metabase](https://github.com/metabase/metabase) repository. The earlier partner driver in [ClickHouse/metabase-clickhouse-driver](https://github.com/ClickHouse/metabase-clickhouse-driver) is archived. If your `plugins` folder still contains `clickhouse.metabase-driver.jar`, you can delete it.

## Connection and Sync

After connecting to a database, you'll see the "Connection and sync" section that displays the current connection status and options to manage your database connection.

Here you can [sync the database schema and rescan field values](../sync-scan.md), and edit connection details.

## Edit connection details

To access or modify your database connection settings, click the **Edit connection details** button.

### Connection string

Paste a connection string here to pre-fill the remaining fields below.

### Display name

The display name for the database in the Metabase interface.

### Host

Your database's IP address (e.g., `98.137.149.56`) or its domain name (e.g., `name.database.com`).

### Port

The database port (e.g., `8123`).

### Username

The username Metabase uses to connect to your database. Create a dedicated database user for Metabase with read-only access to the schemas and tables you want to analyze. For write operations like uploads, actions, or transforms, use a separate [writable connection](../writable-connection.md). For instructions, see [Database users, roles, and privileges](../users-roles-privileges.md). You can set up multiple connections to the same database using different user accounts, each with different sets of privileges.

### Password

The password for the username that you use to connect to the database.

### Databases

Include all of the databases you want to be able to query in Metabase. Separate databases with the space character, e.g., `db1 db2 db3`.

### Scan all databases

Scan all tables from all available ClickHouse databases except the system ones.

### Use a secure connection (SSL)

See [SSL certificates](../ssl-certificates.md).

### Use an SSH-tunnel

If a direct connection to your database isn't possible, you may want to use an SSH tunnel. See [SSH tunneling](../ssh-tunnel.md).

### Disable system wide proxy settings

System-wide proxy settings are disabled by default. You can disable them with this toggle.

### ClickHouse settings (comma-separated)

Here you can add a string to specify additional ClickHouse settings. Separate settings with a comma, like so:

```
allow_experimental_analyzer=1,max_result_rows=100
```

### Max open HTTP connections in the JDBC driver (default: 100)

You can limit the number of HTTP connections in the JDBC driver used to connect Metabase to ClickHouse.

### Allow unfolding of JSON columns

Metabase can unfold `JSON` columns into their component fields, so each JSON key becomes a column. JSON unfolding is on by default. 

If you notice a hit to performance, [turn off JSON unfolding](../../data-modeling/metadata/json-unfolding.md#toggling-json-unfolding-for-a-database). You can also [turn off unfolding for individual columns](../../data-modeling/metadata/json-unfolding.md#toggling-json-unfolding-for-a-specific-column).

### Additional JDBC connection string options

You can append options to the JDBC connection string. All [server settings must be prefixed with `clickhouse_setting_`](https://clickhouse.com/docs/integrations/language-clients/java/jdbc#connection-properties). Separate options with `&`, like so:

```
clickhouse_setting_connection_timeout=1000&clickhouse_setting_socket_timeout=300000
```

### Re-run queries for simple explorations

Turn this option **OFF** if people want to click **Run** (the play button) before applying any [Summarize](../../questions/query-builder/summarizing-and-grouping.md) or filter selections.

By default, Metabase will execute a query as soon as you choose a grouping option from the **Summarize** menu or a filter condition from the [drill-through menu](../../questions/visualizations/drill-through.md). If your database is slow, you may want to disable re-running to avoid loading data on each click.

### Choose when syncs and scans happen

See [syncs and scans](../sync-scan.md#choose-when-syncs-and-scans-happen).

### Periodically refingerprint tables

> Periodic refingerprinting will increase the load on your database.

Turn this option **ON** to scan a sample of values every time Metabase runs a [sync](../sync-scan.md#how-database-syncs-work).

A fingerprinting query examines the first 10,000 rows from each column and uses that data to guesstimate how many unique values each column has, what the minimum and maximum values are for numeric and timestamp columns, and so on. If you leave this option **OFF**, Metabase will only fingerprint your columns once during setup.

## Primary and foreign keys

When Metabase syncs a ClickHouse table, it sets the semantic type of each primary key column to [Entity Key](../../data-modeling/metadata/semantic-types.md#semantic-types-for-any-field). If the table has no `PRIMARY KEY` clause, ClickHouse uses the `ORDER BY` key as the primary key. For example, a table with `ORDER BY (id, created_at)` gets two Entity Key columns: `id` and `created_at`.

If a primary key column already has a semantic type, Metabase keeps it. To make that column an Entity Key, change its semantic type in [table metadata](../../data-modeling/metadata/metadata-editing.md#semantic-type).

Metabase marks only plain columns in the key, not expressions. In a key like `ORDER BY (toDate(created_at), id)`, Metabase marks `id` but not `created_at`.

ClickHouse doesn't have foreign keys. To connect related tables, set a column's semantic type to [Foreign Key](../../data-modeling/metadata/semantic-types.md#semantic-types-for-any-field), then pick the Entity Key column of the other table as its target.

## Writable connection

Set up an additional connection used for write operations. See [Writable connections](../writable-connection.md).

## Uploads

Metabase supports [CSV uploads](../uploads.md) to ClickHouse Cloud and self-hosted single-node ClickHouse deployments. Self-hosted clusters aren't supported.

For self-hosted deployments, the database user must be able to read the `system.clusters` table, as well as create tables and insert data.

## Danger zone

See [Danger zone](../danger-zone.md).
