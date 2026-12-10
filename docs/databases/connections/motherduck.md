---
title: MotherDuck
summary: Connect Metabase to MotherDuck, keep your access token's reach in check, and see which Metabase features work with MotherDuck.
---

# MotherDuck

[MotherDuck](https://motherduck.com) is a hosted data warehouse built on DuckDB. Metabase connects to MotherDuck's Postgres endpoint, so this driver works with databases in your MotherDuck account, not with local DuckDB files. For local DuckDB files, check out [Community drivers](../../developers-guide/community-drivers.md).

To add a database connection, click the **grid** icon in the top right, and go to _Admin > Databases > Add a database_.

Fill out the fields for that database, and click **Save changes** at the bottom.

## Choose an access token

Metabase connects to MotherDuck with an access token. Anyone who can write SQL on this connection in Metabase can do anything the token can, in any database in your MotherDuck account, not only in the database you connect. For example, SQL on this connection can:

- Attach and detach shares. These changes apply to your whole MotherDuck account, not only to the Metabase session.
- Create and drop databases.

Instead of a personal token, we recommend a [read scaling token](https://motherduck.com/docs/key-tasks/authenticating-and-connecting-to-motherduck/read-scaling/), or a token for a dedicated MotherDuck account that can only see this data.

Whatever token you use, SQL on this connection can also read from any URL, with functions like `read_csv('https://example.com/data.csv')`. A query can put data it reads into the URL, so someone who can write SQL can send that data to a server outside your network. The token's scope doesn't limit this, and Metabase doesn't turn it off.

Give the [Query builder and native create queries permission](../../permissions/data.md#query-builder-and-native-create-queries-permission) on MotherDuck databases only to groups you trust with the token's access.

## Connection and sync

After connecting to a database, you'll see the "Connection and sync" section that displays the current connection status and options to manage your database connection.

Here you can [sync the database schema and rescan field values](../sync-scan.md), and edit connection details.

## Edit connection details

You can edit these settings at any time. Click **Save changes** when you're done.

### Connection string

Paste a MotherDuck connection string, like `md:my_db?motherduck_token=YOUR_TOKEN`, to pre-fill the **Display name**, **Database name**, and **Access token** fields. The connection string doesn't include the host, so you still need to fill in **Host**.

### Display name

The display name for the database in the Metabase interface.

### Host

MotherDuck's Postgres endpoint for your organization's region, such as `pg.us-east-1-aws.motherduck.com` or `pg.eu-central-1-aws.motherduck.com`.

### Port

The database port, like `5432`.

### Database name

The name of a database in your MotherDuck account, or of a share attached to it. Metabase syncs only the tables and views in this database.

### Schemas

You can specify which schemas you want to sync and scan. Options are:

- All
- Only these...
- All except...

For the **Only these** and **All except** options, you can input a comma-separated list of schemas, and use the `*` wildcard to match multiple schemas. For example, `b*` matches the schemas bar and baz.

### Access token

A [MotherDuck access token](https://motherduck.com/docs/key-tasks/authenticating-and-connecting-to-motherduck/authenticating-to-motherduck/). See [Choose an access token](#choose-an-access-token).

There's no username field, because MotherDuck ignores the username and identifies you by the token.

There's no SSL setting either, because Metabase always connects to MotherDuck with SSL, and checks MotherDuck's certificate and host name. If you connect through an SSH tunnel, Metabase checks only the certificate.

### Use an SSH tunnel

See [SSH tunneling](../ssh-tunnel.md).

### Allow unfolding of JSON columns

Metabase can unfold JSON columns into component fields to yield a table where each JSON key becomes a column. JSON unfolding is on by default, but you can turn off JSON unfolding if performance is slow.

If you turn on JSON unfolding, you can also toggle the unfolding for individual columns in [table metadata](../../data-modeling/metadata/metadata-editing.md#unfold-json).

### Additional JDBC connection string options

You can append options to the connection string that Metabase uses to connect to MotherDuck, like `connectTimeout=20`.

### Rerun queries for simple explorations

Turn this option **OFF** if people want to click **Run** (the play button) before applying any [Summarize](../../questions/query-builder/summarizing-and-grouping.md) or filter selections.

By default, Metabase runs a query as soon as you choose a grouping option from the **Summarize** menu or a filter condition from the [drill-through menu](../../questions/visualizations/drill-through.md). If your database is slow, you can turn this option off to avoid loading data on each click.

### Choose when syncs and scans happen

See [syncs and scans](../sync-scan.md#choose-when-syncs-and-scans-happen).

### Periodically refingerprint tables

> Periodic refingerprinting increases the load on your database.

Turn this option **ON** to scan a sample of values every time Metabase runs a [sync](../sync-scan.md#how-database-syncs-work).

A fingerprinting query examines the first 10,000 rows from each column and uses that data to guesstimate how many unique values each column has, what the minimum and maximum values are for numeric and timestamp columns, and so on. If you leave this option **OFF**, Metabase only fingerprints your columns once during setup.

## Write SQL in DuckDB's dialect

Metabase talks to MotherDuck over the PostgreSQL protocol, but SQL questions run as DuckDB SQL, not PostgreSQL. See the [DuckDB SQL reference](https://duckdb.org/docs/sql/introduction).

Some differences can surprise people who know PostgreSQL:

- `/` always returns a floating-point number, even when you divide two integers. For integer division, use `//`.
- The `~` regex operator matches the whole string, not part of it.
- NULLs sort last, even with `DESC`.
- Quoted identifiers are case-insensitive, so `"Name"` and `"name"` are the same column.
- The default schema is `main`, not `public`.

If a SQL question runs `ATTACH` and `USE` to switch to another database, the switch doesn't carry over to other questions or to syncs. Each time Metabase takes a connection from its pool, it switches back to the database in [Database name](#database-name).

DuckDB's regex engine doesn't support lookaheads or lookbehinds. So on MotherDuck, Metabase doesn't offer the shortcuts that extract the domain, subdomain, host, or path from email and URL columns.

## Writable connection

A read scaling token can't write. To keep the main connection on a read scaling token, add a [writable connection](../writable-connection.md) with a token that can write. Metabase uses the writable connection for features that write to your database, like uploads and transforms.

A read scaling token reads from replicas that can be up to two minutes behind. So with a read scaling token on the main connection, a new table from an upload or a transform can take up to two minutes to show up in syncs and queries.

## Uploads

Metabase supports [CSV uploads](../uploads.md) to MotherDuck. Uploads need a token that can write, so use a token that isn't a read scaling token, or set up a [writable connection](#writable-connection).

If you see a sequence like `my_upload__mb_row_id_seq` next to an uploaded table, Metabase created it to fill in the table's `_mb_row_id` column. Each uploaded table gets a sequence of its own in the same schema. If you delete the uploaded table in Metabase, Metabase deletes the sequence too.

Text columns in uploaded tables have no length limit.

## Transforms

Metabase supports query-based and Python [transforms](../../data-modeling/transforms/transforms-overview.md) on MotherDuck, and [transform tests](../../data-modeling/transforms/tests.md). Python transforms require the [Advanced transforms add-on](../../data-modeling/transforms/addons.md). Like uploads, transforms need a token that can write. Each run of a query-based transform replaces the target table in one step, so if a run fails, the previous table stays in place.

## Database routing

{% include plans-blockquote.html feature="Database routing" %}

Metabase supports [database routing](../../permissions/database-routing.md) on MotherDuck, so a question can run against a different database with the same schema, depending on who's viewing it.

## Features MotherDuck doesn't support

Metabase doesn't support these features on MotherDuck:

- [Data actions](../../data-modeling/data-actions.md) and [editable tables](../../data-modeling/editable-tables.md)
- [Model persistence](../../data-modeling/models/model-persistence.md)
- [Connection impersonation](../../permissions/impersonation.md)

## Danger zone

See [Danger zone](../danger-zone.md).

## Further reading

- [Managing databases](../../databases/connecting.md)
- [Metadata editing](../../data-modeling/metadata/metadata-editing.md)
- [Models](../../data-modeling/models/models.md)
- [Setting data access permissions](../../permissions/data.md)
