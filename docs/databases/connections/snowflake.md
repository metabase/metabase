---
title: Snowflake
summary: Connect Metabase to Snowflake, including key-pair and other authentication methods and every connection setting.
redirect_from:
  - /docs/latest/administration-guide/databases/snowflake
---

# Snowflake

To add a database connection, click the **grid** icon in the top right, and navigate to **Admin** > **Databases** > **Add a database**.

You can edit these settings at any time. Just remember to save your changes.

## Connection string

Paste a connection string here to pre-fill the remaining fields below.

### Display name

The display name for the database in the Metabase interface.

### Account or hostname

You have the option of using an account name or hostname. Your hostname is your database's IP address or its domain name (e.g., database.example.com).

If your URL includes your database's region, you can connect using an account name, otherwise connect using a hostname.

#### AWS

Connect with an account name.

Enter your Account identifier with the region that your Snowflake cluster is running on. E.g., `xxxxxxxxx.us-east-3.aws`. For example, if you're running Snowflake on AWS and your account URL is `https://az12345.ca-central-1.snowflakecomputing.com`:

- `<account_identifier>`: `az12345.ca-central-1`.
- `<cloud_platform>`: `aws`.

You'd enter `az12345.ca-central-1.aws` as the account name in Metabase.

Not all regions require the cloud platform identifier. If you're in `us-west-2`, you would enter `az12345` as the account name. For the requirements per region, see [the official Snowflake's documentation](https://docs.snowflake.com/en/user-guide/admin-account-identifier.html#non-vps-account-locator-formats-by-cloud-platform-and-region).

#### app.snowflake.com

Connect with a host name.

You can get your host name by going to Admin > Accounts. The Account name will be under Accounts. Click on the account you want to use, and click on the link icon to copy the host URL: that's your host name. In the image below, Metabot is discreetly covering sensitive info. The "Copy account URL" link on the right is what you're looking for:

![Snowflake copy account URL](https://cdn.metabase.com/docs/46e26170467e096f42ec3ab71874a2c5bf4f61f06b4e6f84ed963b56e0a720f9/snowflake-copy-account-url.png)

Learn more about [Account Identifiers in Snowflake](https://docs.snowflake.com/en/user-guide/admin-account-identifier).

### Username

The username Metabase uses to connect to your database. Create a dedicated database user for Metabase with read-only access to the schemas and tables you want to analyze. For write operations like uploads, actions, or transforms, use a separate [writable connection](../writable-connection.md). For instructions, see [Database users, roles, and privileges](../users-roles-privileges.md). You can set up multiple connections to the same database using different user accounts, each with different sets of privileges.

On your app.snowflake.com account page, you can find Users and roles under Admin > Users & Roles.

### Authentication method

Pick how Metabase authenticates to Snowflake:

- **RSA key pair** — key-based auth.
- **Workload Identity Federation** — keyless auth using a token from an OIDC provider, AWS, Azure, or Google Cloud.
- **OAuth 2.0 (client credentials)** — auth with an access token from your identity provider.
- **Username & password** — Snowflake blocks password authentication for service users by October 2026.

The fields that appear below depend on which method you pick.

### Password

The password for the username that you use to connect to the database. Snowflake blocks password authentication for service users by October 2026; use RSA key pair, Workload Identity Federation, or OAuth instead.

### RSA private key (PEM)

Not required. You have the option of using a **Local file path** or an **Uploaded file path**. If you're on Metabase Cloud, you'll need to select **Uploaded file path** and upload your certificate.

### Private key passphrase

Only required if your private key is encrypted.

### Workload Identity Federation

Metabase forwards a workload-identity token to Snowflake; Snowflake validates it against a service user you provision with `CREATE USER ... WORKLOAD_IDENTITY = (...)`. See Snowflake's [Workload identity federation docs](https://docs.snowflake.com/en/user-guide/workload-identity-federation) for the trust-policy syntax.

#### Workload identity provider

- **OpenID Connect (JWT)** — you supply the token (see next two fields).
- **AWS**, **Azure**, or **Google Cloud** — no additional credential fields in Metabase. Attach an AWS IAM role, an Azure managed identity, or a GCP service account to the host running Metabase; the Snowflake driver picks it up.

#### OIDC token

A JWT you paste into Metabase. Convenient for a one-off test. Metabase does not refresh the token, so once it expires the connection will fail until you paste a new one.

#### OIDC token file path

Path to a file on the Metabase server that contains the JWT (for example, a Kubernetes projected service-account token at `/var/run/secrets/tokens/oidc-token`). The Snowflake driver re-reads this file per connection, so tokens rotated in place — the standard Kubernetes pattern — flow through without any change in Metabase.

If both the pasted token and the file path are set, the file path wins.

### OAuth 2.0 (client credentials)

Connect with an access token from your identity provider. You'll first need to set up [External OAuth](https://docs.snowflake.com/en/user-guide/oauth-ext-overview) in Snowflake.

#### OAuth client ID

The client ID that your identity provider issued for Snowflake access.

#### OAuth client secret

The client secret that your identity provider issued with the client ID.

#### OAuth token request URL

Your identity provider's token endpoint, for example `https://your-idp.example.com/oauth2/v1/token`.

#### OAuth scope (optional)

Space-separated scopes, for example `session:role:ANALYST`. Leave blank to use the role from the **Role** field.

### Warehouse

Snowflake warehouse. If the user lacks a default warehouse, you'll need to enter the warehouse to connect to.

On app.snowflake.com, you can find warehouses under Admin > Warehouses.

### Spillover warehouses

Optional. A comma-separated list of extra warehouses, in priority order. Use this to handle concurrency without a multi-cluster warehouse.

Metabase sends each query to the first warehouse that has capacity, starting with the main [warehouse](#warehouse). A warehouse has capacity when it has no queued queries and runs fewer queries than the limit in **Concurrent queries per warehouse before spillover** (default: 8). When all warehouses are busy, Metabase picks the least loaded one. At low load, only the main warehouse runs, so the spillover warehouses can auto-suspend.

Metabase reads the load of each warehouse with `SHOW WAREHOUSES` at most once every five seconds, so queries from other tools on the same warehouses count too.

A warehouse can also queue queries below that limit, for example when it runs a few heavy queries. To handle that case, set **Seconds in a warehouse queue before spillover**. When a query waits in the queue of a warehouse for that long, Metabase moves it to the least loaded warehouse that the query hasn't tried yet. The query on the last warehouse left to try has no time limit, so a query doesn't fail when all warehouses are busy. Leave the field empty to keep queued queries where they are.

The role Metabase uses needs the `USAGE` and `MONITOR` privileges on every warehouse in the list. If you use [connection impersonation](../../permissions/impersonation.md), each impersonated role needs them too.

```sql
GRANT USAGE, MONITOR ON WAREHOUSE birds_spill_1 TO ROLE metabase;
```

### Database name (case sensitive)

The name of the database you want to connect to in Snowflake. On app.snowflake.com you can find databases under Data > Databases.

### Schemas (optional)

You can specify which schemas you want to sync and scan. If no schema is passed, then all schemas available to that user and role will be listed as folders in Metabase.

Schema options include:

- All
- Only these...
- All except...

For the **Only these** and **All except** options, you can input a comma-separated list of values to tell Metabase which schemas you want to include (or exclude). For example:

```
FOO,BAR,BAZ
```

You can use the `*` wildcard to match multiple schemas.

Let's say you have three schemas: FOO, BAR, and BAZ.

- If you have **Only these...** set, and enter the string `B*`, you'll sync with bar and baz.
- If you have **All except...** set, and enter the string `B*`, you'll just sync foo.

Note that only the `*` wildcard is supported; you can't use other special characters or regexes.

### Role (optional)

> **WARNING:** Metabase gets _all the permissions_ combined from _every_ role you grant the user in Snowflake. Setting the 'Role' here just adds the role to the connection string to tell Snowflake which role to default to – it **won't restrict** access on its own. So **be careful which roles you assign to the connection user**: if down the line you grant that user broader roles in Snowflake, Metabase will automatically get those new permissions, potentially showing data you didn't mean for it to see. If instead you want Metabase to issue `SET ROLE` commands before querying anything, check out [connection impersonation](../../permissions/impersonation.md).

Specify a role to override the database user's default role. For example, if the database user `METABASE` has the roles:

- Default role `APPLICATION`.
- Additional role `ANALYTICS`.

You can enter `ANALYTICS` in the Role field to ensure that the `METABASE` user connects to Snowflake using the `ANALYTICS` role by default.

### Use an SSH tunnel

See our [guide to SSH tunneling](../ssh-tunnel.md).

### Additional JDBC connection string options

Some databases allow you to append options to the connection string that Metabase uses to connect to your database.

### Re-run queries for simple explorations

Turn this option **OFF** if people want to click **Run** (the play button) before applying any [Summarize](../../questions/query-builder/summarizing-and-grouping.md) or filter selections.

By default, Metabase will execute a query as soon as you choose a grouping option from the **Summarize** menu or a filter condition from the [drill-through menu](../../questions/visualizations/drill-through.md). If your database is slow, you may want to disable re-running to avoid loading data on each click.

### Choose when syncs and scans happen

See [syncs and scans](../sync-scan.md#choose-when-syncs-and-scans-happen).

#### Periodically refingerprint tables

> Periodic refingerprinting will increase the load on your database.

Turn this option **ON** to scan a sample of values every time Metabase runs a [sync](../sync-scan.md#how-database-syncs-work).

A fingerprinting query examines the first 10,000 rows from each column and uses that data to guesstimate how many unique values each column has, what the minimum and maximum values are for numeric and timestamp columns, and so on. If you leave this option **OFF**, Metabase will only fingerprint your columns once during setup.

## Writable connection

Set up an additional connection used for write operations. See [Writable connections](../writable-connection.md).

## Database routing

With database routing, an admin can build a question once using one database, and the question will run its query against a different database with the same schema depending on who is viewing the question.

See [Database routing](../../permissions/database-routing.md).

## Danger zone

See [Danger zone](../danger-zone.md).

## Further reading

- [Managing databases](../../databases/connecting.md)
- [Metadata editing](../../data-modeling/metadata/metadata-editing.md)
- [Models](../../data-modeling/models/models.md)
- [Setting data access permissions](../../permissions/data.md)
