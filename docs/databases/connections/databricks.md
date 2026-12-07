---
title: Databricks
summary: Connect Metabase to Databricks, including authentication, catalogs, and every connection setting.
---

# Databricks

To add a database connection, click the **grid** icon in the top right, and navigate to **Admin** > **Databases** > **Add a database**. Then select **Databricks**.

You can edit these settings at any time. Just remember to save your changes.

## Edit connection details

### Connection string

Paste a connection string here to pre-fill the remaining fields below.

### Display name

The display name for the database in the Metabase interface.

### Host

Your database's IP address, or its domain name (e.g., `xxxxxxxxxx.cloud.databricks.com` or `adb-xxxxx.azuredatabricks.net`). This is the value of your Databricks compute resource's Server Hostname.

See [Compute settings for the Databricks JDBC Driver](https://docs.databricks.com/en/integrations/jdbc/compute.html).

### HTTP path

This is the Databricks compute resource's HTTP Path value. This value is often a SQL warehouse endpoint in the format `/sql/1.0/endpoints/abcdef1234567890`. See [Connect to a SQL warehouse](https://docs.databricks.com/en/compute/sql-warehouse/index.html).

Additionally, see [Compute settings for the Databricks JDBC Driver](https://docs.databricks.com/en/integrations/jdbc/compute.html).

### Authentication

You can authenticate with Databricks with a personal access token (PAT), a service principal using OAuth (OAuth M2M), or workload identity federation.

Select the method you want to use in **Authentication method**.

#### Personal access token authentication

See [Personal Access Token (PAT)](https://docs.databricks.com/en/dev-tools/auth/pat.html).

#### Authenticate access with a service principal using OAuth (OAuth M2M)

See [Authenticate access with a service principal using OAuth](https://docs.databricks.com/en/dev-tools/auth/oauth-m2m.html).

#### Workload identity federation

With workload identity federation, Metabase connects with a token from your identity provider, so you don't store a long-lived Databricks secret in Metabase. Databricks checks the token against a federation policy that you set up in Databricks. To use it, select **Workload Identity Federation** in **Authentication method**. See [Authenticate access to Databricks using OAuth token federation](https://docs.databricks.com/aws/en/dev-tools/auth/oauth-federation).

##### Workload identity provider

- **OpenID Connect (JWT)**: You give Metabase the token. For production, enter the path of a file that contains the token. To test the connection, you can paste a token instead.
- **Google Cloud**: For a Metabase that runs on Google Cloud. Metabase gets an identity token for the machine's default service account from the Google Cloud metadata server.

On Metabase Cloud, only **OpenID Connect (JWT)** with a pasted token is available.

##### Service principal client ID

Optional. The application ID of the Databricks service principal whose federation policy checks the token. Leave it blank for account-wide federation.

##### OIDC token (inline, for testing)

A JWT that you paste into Metabase, for a one-off test. Metabase doesn't refresh this token, so once it expires, the connection fails until you paste a new one.

##### OIDC token file path

The path to a file on the Metabase server that contains the JWT, like `/var/run/secrets/tokens/oidc-token`. When the token expires (the time in its `exp` claim), Metabase reads the file again, so a token that's rotated in place keeps working.

If you set both a pasted token and a file path, Metabase uses the file.

##### Token audience

Only for **Google Cloud**, and required. The audience in your Databricks federation policy. Metabase asks the metadata server for a token with this audience.

### Enable multiple catalogs

Toggle on to sync multiple catalogs. If you enable this, you'll be able to [specify which catalogs to sync](#catalogs-and-schemas).

### Default catalog

Required. You must specify a default catalog (so you don't have to deal with catalog qualification in native queries).

You can't sync Databricks's legacy catalogs, however, including the `samples` or `hive_metastore` catalogs.

### Catalogs and schemas

You can specify which catalogs and schemas you want to sync and scan. Options are:

- All
- Only these...
- All except...

For the **Only these** and **All except** options, you can input a comma-separated list of values to tell Metabase which catalogs and schemas you want to include (or exclude). For example:

```
foo,bar,baz
```

You can use the `*` wildcard to match multiple schemas.

Let's say you have three schemas: foo, bar, and baz.

- If you have **Only these...** set, and enter the string `b*`, you'll sync with bar and baz.
- If you have **All except...** set, and enter the string `b*`, you'll just sync foo.

Note that only the `*` wildcard is supported; you can't use other special characters or regexes.

### Additional JDBC connection string options

You can append options to the connection string that Metabase uses to connect to your database. E.g., `IgnoreTransactions=0`.

See [Compute settings for the Databricks JDBC Driver](https://docs.databricks.com/en/integrations/jdbc/compute.html).

#### Set options based on whether Metabase can reach your workspace storage

How the driver returns large query results depends on whether Metabase can reach your Databricks workspace's cloud storage.

If Metabase can reach your workspace storage, set `UseThriftClient=0` to use CloudFetch.

If Metabase can't reach your workspace storage, add these options to return results inline:

```txt
UseThriftClient=0;EnableQueryResultDownload=0;UseBoundedSeaApi=1
```

### Re-run queries for simple explorations

Turn this option **OFF** if people want to click **Run** (the play button) before applying any summarizations or filters in the query builder.

By default, Metabase will execute a query as soon as you choose a grouping option from the **Summarize** menu or a filter condition from the [drill-through menu](../../questions/visualizations/drill-through.md). If your database is slow, you may want to disable re-running to avoid loading data on each click.

### Choose when syncs and scans happen

See [syncs and scans](../sync-scan.md#choose-when-syncs-and-scans-happen).

### Periodically refingerprint tables

> Periodic refingerprinting will increase the load on your database.

Turn this option **ON** to scan a sample of values every time Metabase runs a [sync](../sync-scan.md#how-database-syncs-work).

A fingerprinting query examines the first 10,000 rows from each column and uses that data to guesstimate how many unique values each column has, what the minimum and maximum values are for numeric and timestamp columns, and so on. If you leave this option **OFF**, Metabase will only fingerprint your columns once during setup.

## Writable connection

Set up an additional connection used for write operations. See [Writable connections](../writable-connection.md).

## Database routing

With database routing, an admin can build a question once using one database, and the question will run its query against a different database with the same schema depending on who is viewing the question.

When **multi-catalog is not enabled**, you can route between catalogs on the same host. If multi-catalog is enabled, then you can only route between databases on separate hosts.

See [Database routing](../../permissions/database-routing.md).

## Danger zone

See [Danger zone](../danger-zone.md).

## Further reading

- [Managing databases](../../databases/connecting.md)
- [Metadata editing](../../data-modeling/metadata/metadata-editing.md)
- [Models](../../data-modeling/models/models.md)
- [Setting data access permissions](../../permissions/data.md)
