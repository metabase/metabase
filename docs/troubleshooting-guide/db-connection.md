---
title: Troubleshooting database connections
summary: Figure out whether a failed database connection is coming from Metabase or your database server, and fix the common connection errors.
redirect_from:
  - /docs/latest/troubleshooting-guide/datawarehouse
---

# Troubleshooting database connections

If you can't connect to your database, you'll need to figure out if the problem is happening with Metabase or your database server.

If your database connection is successful, but the tables aren't showing up in the [Data Browser](../exploration-and-organization/data-model-reference.md), go to [Troubleshooting missing tables](./cant-see-tables.md).

## Troubleshooting connections to Metabase

1. Go to **Admin** > **Databases** and select your database to confirm that your connection hasn’t been changed or deleted.

   - If Metabase hasn't started syncing with your database, click **Sync database schema**.

   - If Metabase is taking a long time to sync, go to [Troubleshooting syncs and scans](./sync-fingerprint-scan.md).

2. Go to **Admin** > **Tools** > **Logs** to check if Metabase failed to sync [due to an error](#common-database-connection-errors).

   - If the logs feel overwhelming, check out [How to read the server logs](./server-logs.md).

If you don't have access to the Metabase Admin panel, you'll need to ask the person who set up your Metabase.

## Troubleshooting connections to the database server

1. [Check that the data warehouse server is running](#checking-the-server-status).

2. Check if you can connect to the data warehouse from another client using the machine that you’re running Metabase on.

   - If you can access the server from a bastion host or another machine, [check if your Metabase's IP address has access to your database server](#checking-your-server-access).

   - If you're running Metabase Cloud, check that you've [whitelisted our IP addresses](https://www.metabase.com/docs/latest/cloud/ip-addresses-to-whitelist).

3. Make sure that Metabase is using a role with the necessary privileges to connect to your data warehouse. See [Granting database privileges](../databases/users-roles-privileges.md).

The steps above will help you detect whether the problem is occurring outside of Metabase. To _fix_ problems with your database server, you'll need to refer to the docs for your database or cloud service. Remember to [test your database connection](#testing-the-connection-status) after you make changes.

If you don't have access to the data warehouse server, you’ll need to ask the person who manages your database or data warehouse.

## Troubleshooting BigQuery and Google Drive connections

See [Troubleshooting BigQuery and Google Drive connections](./bigquery-drive.md)

## Common database connection errors

### Your question took too long

If you see this error message in the Metabase interface, go to [Troubleshooting timeouts](./timeout.md).

### Connections cannot be acquired from the underlying database

If you see this error message in the [logs](./server-logs.md) (**Admin** > **Tools** > **Logs**):

1. Go to **Admin** > **Databases** and select your database.
2. Go to **Advanced options** > **Additional JDBC connection string options** and add `trustServerCertificate=true`.
3. Click **Save**.

The version of Metabase you're using to connect to your data warehouse must support your database's version. For example, Metabase versions older than 46 lack support for Microsoft SQL Server 2022.

### Connection detail may not contain `? & ; #`

If you see an error like `Connection detail dbname may not contain ? & ; #`, a connection field that Metabase builds into the database's connection URL, like the host, port, or database name, contains `?`, `&`, `;`, or `#`. Metabase refuses these characters in those fields, even when they're percent-encoded, like `%3B` for `;`. The error names the field by its internal name, like `dbname` for **Database name** or `host` for **Host**.

Metabase checks these fields when you test or save a connection. For most databases, Metabase also checks them when it connects, so a database that you saved earlier with one of these characters stops connecting until you fix the field.

1. Go to **Admin** > **Databases** and select your database.
2. Remove the character from the field that the error names.
3. Click **Save**.

### Potentially dangerous keys in additional options

If you see the error `Potentially dangerous keys in additional options`, the additional connection string options of your database, like **Additional JDBC connection string options**, contain an option that Metabase refuses.

For every JDBC database, Metabase refuses `socketFactory`, `sslfactory`, `hostnameverifier`, `sslpasswordcallback`, `xmlFactoryFactory`, `loggerFile`, `queryInterceptors`, and `dnsResolver`. Some databases refuse more options, like [Amazon Athena](../databases/connections/athena.md#additional-athena-connection-string-options), [Amazon Redshift](../databases/connections/redshift.md#additional-jdbc-connection-string-options), [SQL Server](../databases/connections/sql-server.md#additional-jdbc-connection-string-options), and [Vertica](../databases/connections/vertica.md#additional-jdbc-connection-string-options).

Metabase refuses the options if a name appears anywhere in them, even inside a value or a longer name. For example, `socketFactory` matches `socketFactoryClass`. Case, percent-encoding, whitespace, and the characters `_ . - +` don't matter.

Metabase checks the options when you test or save a connection. For most databases, Metabase also checks them when it connects, so a database that you saved earlier with one of these options stops connecting until you remove the option.

1. Go to **Admin** > **Databases** and select your database.
2. Remove the option from the additional connection string options.
3. Click **Save**.

If the error says `Potentially dangerous keys in connection details` instead, the name is in the **Host** field (SQL Server only), or in the name of a connection detail that someone set through the API.

## Testing a database connection

As you work through the troubleshooting steps in this guide, you can check if each component is working as expected:

- [Server status](#checking-the-server-status)
- [Server access](#checking-your-server-access)
- [Connection status](#testing-the-connection-status)

### Checking the server status

If you’re using a hosted database service, go to the console and verify its status.

If you have direct access to a command-line interface, log in and make sure that your database is running and accepting queries.

### Checking your server access

To verify that your Metabase's IP address can access the database server:

1. Use the [netcat](https://en.wikipedia.org/wiki/Netcat) command `nc` (or your operating system’s equivalent) to check if you can connect to the host on a given port. Note that different databases use different ports by default.

2. If you're running Metabase Cloud, check that you've [whitelisted our IP addresses](https://www.metabase.com/docs/latest/cloud/ip-addresses-to-whitelist).

3. Check that your database credentials are correct.

#### Example commands

To verify the port used in a default PostgreSQL configuration (which listens on port 5432):

```
nc -v your-db-host 5432
```

To verify your credentials for a PostgreSQL database (you'll see an error if the database name or the user/password are incorrect):

```
psql -h HOSTNAME -p PORT -d DATABASENAME -U DATABASEUSER
```

### Testing the connection status

1. Go to the Metabase [SQL editor](../questions/native-editor/writing-sql.md).
2. Test the connection to your database by running:
   ```sql
   SELECT 1
   ```

## Related problems

- [My connection or query is timing out](./timeout.md).
- [My database is slow](./db-performance.md).

## Are you still stuck?

If you can’t solve your problem using the troubleshooting guides:

- Search or ask the [Metabase community][discourse].
- Search for [known bugs or limitations][known-issues].
- Hire a [Metabase Expert](https://www.metabase.com/partners){:target="\_blank"}.

[discourse]: https://discourse.metabase.com/
[known-issues]: ./known-issues.md
