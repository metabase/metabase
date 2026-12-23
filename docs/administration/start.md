---
title: Administering Metabase
summary: How to set up a Metabase for your organization and keep it running, roughly in the order you'll do it.
---

# Administering Metabase

## Choose where to run Metabase

With [Metabase Cloud](https://www.metabase.com/docs/latest/cloud/start), we run Metabase for you, including upgrades and backups. To run it yourself, see [Installing Metabase](../installation-and-operation/installing-metabase.md). [Metabase Cloud versus self-hosting](https://www.metabase.com/docs/latest/cloud/cloud-vs-self-hosting) compares the two.

If you self-host, don't use the built-in H2 database in production. Metabase stores your questions, dashboards, and settings in its application database, so [set up PostgreSQL, MySQL, or MariaDB](../installation-and-operation/configuring-application-database.md) before people start using Metabase. If you've already started on H2, [migrate off it](../installation-and-operation/migrating-from-h2.md).

The first time you open Metabase, [setup](../getting-started/setting-up-metabase.md) has you create an admin account and connect a database.

## Connect your data

Create a database user for Metabase with only the [privileges it needs](../databases/users-roles-privileges.md), then [add the database](../databases/connecting.md). Each database has its own connection guide. After you connect a database, Metabase [syncs and scans](../databases/sync-scan.md) it to pick up its tables and columns.

For data that isn't in a database, people can [upload CSV files](../databases/uploads.md), and on Metabase Cloud you can [sync Google Sheets](https://www.metabase.com/docs/latest/cloud/google-sheets).

## Configure Metabase

When you first set up Metabase, configure these settings:

- [Site URL](../configuring-metabase/settings.md#site-url) (self-hosted only)
- [Email](../configuring-metabase/email.md) and [Slack](../configuring-metabase/slack.md) for alerts and dashboard subscriptions
- [Localization](../configuring-metabase/localization.md) for language, timezone, and number formats

To match Metabase to your brand, see [Appearance](../configuring-metabase/appearance.md) (Pro and Enterprise plans).

Everything else is in the [configuration overview](../configuring-metabase/start.md). You can also configure Metabase with [environment variables](../configuring-metabase/environment-variables.md), or with a [config file](../configuring-metabase/config-file.md) on self-hosted Pro and Enterprise plans.

## Add people

[Create accounts](../people-and-groups/managing.md#creating-an-account) in Metabase, or set up [SSO](../authentication/start.md) so people sign in with an account they already have. Google Sign-in and LDAP work on all plans. SAML, JWT, OIDC, and [SCIM provisioning](../authentication/user-provisioning.md) need a Pro or Enterprise plan.

To control what people can access, add them to [groups](../people-and-groups/managing.md#groups). Metabase grants permissions to groups, not to individual people, so create groups that match how you want to divide access. For example, you can create a group for each team at your company.

You can also set rules for [passwords](../authentication/passwords.md), [session expiration](../authentication/session-expiration.md), and [two-factor authentication](../authentication/two-factor-authentication.md).

## Set permissions

If a person belongs to more than one group, they get the broadest access that any of those groups has. Everyone is in the All users group, so restrict that group first. Otherwise, its permissions override any stricter limits you set for other groups.

Most of the time, you'll set:

- [Data permissions](../permissions/data.md): What data a group can view and query.
- [Collection permissions](../permissions/collections.md): Which collections a group can view and curate.
- [Application permissions](../permissions/application.md): Which admin tools a group can use (Pro and Enterprise plans).

If people need to see different rows of the same tables, like customers who should only see their own data, see [data isolation methods](../permissions/data-isolation-methods.md).

For more, see the [permissions introduction](../permissions/introduction.md).

## Secure your Metabase

If you self-host, go through the [security best practices](../security/security-best-practices-self-hosting.md). On self-hosted Pro and Enterprise plans, the [security center](../security/security-center.md) lists Metabase's security advisories and checks your settings.

## Back up and upgrade

On Metabase Cloud, we handle backups and upgrades. If you self-host, [back up](../installation-and-operation/backing-up-metabase-application-data.md) your application database, and [upgrade](../installation-and-operation/upgrading-metabase.md) regularly to get fixes and security patches.

To move content between Metabases, like from staging to production, use [serialization](../installation-and-operation/serialization.md) (Pro and Enterprise plans).

## Monitor your Metabase

[Monitor](../monitor/start.md) shows you what's broken, like erroring questions and failing alerts, and what Metabase is doing in the background. Some Monitor tools need a Pro or Enterprise plan. [Usage analytics](../monitor/usage-analytics.md) (Pro and Enterprise plans) shows who's using what.

If something's not working, see [Troubleshooting](../troubleshooting-guide/index.md).
