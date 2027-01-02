---
title: MariaDB
summary: Connect Metabase to MariaDB, including which versions are supported and every connection setting.
---

# MariaDB

> This page covers connecting to MariaDB as a _data warehouse_. For using MariaDB as Metabase's _application database_, see [Configuring the Metabase application database](../../installation-and-operation/configuring-application-database.md).

To add a database connection, click the **grid** icon in the top right, and navigate to **Admin** > **Databases** > **Add a database**.

MariaDB shares a driver with MySQL, so select the **MySQL** driver.

## Supported versions

Metabase supports the oldest supported version of Maria DB through the latest stable version. See [MariaDB Server releases](https://mariadb.com/docs/release-notes/community-server).

## Edit connection details

You can edit these settings at any time. Just remember to save your changes.

### Connection string

Paste a connection string here to pre-fill the remaining fields below.

### Display name

The display name for the database in the Metabase interface.

### Host

Your database's IP address, or its domain name (e.g., esc.mydatabase.com).

### Port

The database port. E.g., 3306.

### Username

The username Metabase uses to connect to your database. Create a dedicated database user for Metabase with read-only access to the schemas and tables you want to analyze. For write operations like uploads, actions, or transforms, use a separate [writable connection](../writable-connection.md). For instructions, see [Database users, roles, and privileges](../users-roles-privileges.md). You can set up multiple connections to the same database using different user accounts, each with different sets of privileges. To sync foreign keys from MariaDB, the user also needs the [`SHOW VIEW` privilege](#privileges-to-sync-foreign-keys).

### Password

The password for the username that you use to connect to the database.

### Use a secure connection (SSL)

You can paste your server's SSL certification chain.

### Use an SSH tunnel

See our [guide to SSH tunneling](../ssh-tunnel.md).

### Unfold JSON Columns

JSON folding is not supported for MariaDB databases.

### Additional JDBC connection string options

You can append options to the connection string that Metabase uses to connect to your database.

### Re-run queries for simple explorations

Turn this option **OFF** if people want to click **Run** (the play button) before applying any [summarize](../../questions/query-builder/summarizing-and-grouping.md) or [filter](../../questions/query-builder/filters.md) selections.

By default, Metabase will execute a query as soon as you choose a grouping option from the **Summarize** menu or a filter condition from the [drill-through menu](../../questions/visualizations/drill-through.md). If your database is slow, you may want to disable re-running to avoid loading data on each click.

### Choose when syncs and scans happen

See [syncs and scans](../sync-scan.md#choose-when-syncs-and-scans-happen).

#### Database syncing

If you've selected **Choose when syncs and scans happen** > **ON**, you'll be able to set:

- The frequency of the [sync](../sync-scan.md#how-database-syncs-work): hourly (default) or daily.
- The time to run the sync, in the timezone of the server where your Metabase app is running.

#### Scanning for filter values

Metabase can scan the values present in each field in this database to enable checkbox filters in dashboards and questions. This can be a resource-intensive process, particularly if you have a large database.

If you've selected **Choose when syncs and scans happen** > **ON**, you'll see the following options under **Scanning for filter values**:

- **Regularly, on a schedule** allows you to run [scan queries](../sync-scan.md#how-database-scans-work) at a frequency that matches the rate of change to your database. The time is set in the timezone of the server where your Metabase app is running. This is the best option for a small database, or tables with distinct values that get updated often.
- **Only when adding a new filter widget** is a great option if you want scan queries to run on demand. Turning this option **ON** means that Metabase will only scan and cache the values of the field(s) that are used when a new filter is added to a dashboard or SQL question.
- **Never, I'll do this manually if I need to** is an option for databases that are either prohibitively large, or which rarely have new values added. Use the [Re-scan field values](../sync-scan.md#manually-scanning-column-values) button to run a manual scan and bring your filter values up to date.

### Periodically refingerprint tables

> Periodic refingerprinting will increase the load on your database.

Turn this option **ON** to refresh the fingerprints of columns that already have one. Metabase refreshes fingerprints after scheduled [syncs](../sync-scan.md#how-database-syncs-work) that find no other columns to fingerprint.

A fingerprinting query samples about 10,000 rows from each table and uses that data to guesstimate how many unique values each column has, what the minimum and maximum values are for numeric and timestamp columns, and so on. If you leave this option **OFF**, Metabase only fingerprints columns that don't have an up-to-date fingerprint, like new columns and columns whose data type changed.

## Syncing records that include JSON

JSON schema inference doesn't work with MariaDB, due to implementation differences between MySQL and MariaDB.

## Privileges to sync foreign keys

To detect foreign keys during a sync, Metabase's database user needs the `SHOW VIEW` privilege on the database, as well as `SELECT` on the tables you want to analyze:

```sql
GRANT SHOW VIEW ON YOUR_DATABASE.* TO 'metabase'@'YOUR_HOST';
```

Metabase finds foreign keys by reading the `information_schema.TABLE_CONSTRAINTS` table. If the user has only `SELECT`, MariaDB shows no rows in that table, so the sync finishes without errors, but no columns get a foreign key. `SHOW VIEW` is a read-only privilege.

If you add `SHOW VIEW` to an existing connection, [sync the database schema](../sync-scan.md#manually-syncing-tables-and-columns) to pick up the foreign keys.

## Passwords with special characters

If your password contains characters that aren't UTF-8, then you might need to add an additional variable to the connection string `passwordCharacterEncoding=<your_encoding_here>`. This ensures that MariaDB understands the special characters in the password during authentication.

## Writable connection

Set up an additional connection used for write operations. See [Writable connections](../writable-connection.md).

## Database routing

With database routing, an admin can build a question once using one database, and the question will run its query against a different database with the same schema depending on who is viewing the question.

See [Database routing](../database-routing.md).

## Danger zone

See [Danger zone](../danger-zone.md).

## Further reading

- [MySQL](./mysql.md)
- [Managing databases](../../databases/connecting.md)
- [Metadata editing](../../data-modeling/metadata/metadata-editing.md)
- [Models](../../data-modeling/models/models.md)
- [Setting data access permissions](../../permissions/data.md)
