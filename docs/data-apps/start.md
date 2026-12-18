---
title: Data apps overview
summary: Build a custom app on your Metabase data with an AI coding agent, with its own pages and layout, and let people add and edit data from it.
---

# Data apps overview

> **Beta:** Data apps are in beta.

{% include plans-blockquote.html feature="Data apps" is_plural=true %}

Data apps are custom apps that you build on your Metabase data with an AI coding agent. Like dashboards, data apps show your data from your semantic layer. But an app can have any layout and its own pages, and people can add, edit, and delete data from the app. A data app runs with the permissions of the person who opens it, so people see only the Metabase data that they're allowed to see.

## When to use a data app

Start with a [dashboard](../dashboards/introduction.md). Dashboards have more features than data apps, like [subscriptions](../dashboards/subscriptions.md), [public links](../embedding/public-links.md), [guest embeds](../embedding/guest-embedding.md), and SQL questions. You can build a dashboard yourself, or have an AI agent build it with [Metabot](../ai/metabot.md#create-and-edit-dashboards-with-metabot), the [MCP server](../ai/mcp.md), or the [Metabase CLI](../installation-and-operation/metabase-cli.md).

Use a data app when you need a layout or an interface that a dashboard can't give you, like a portal with its own pages, a review queue, or a form that adds or edits rows. In exchange, data apps have fewer features than dashboards:

- Only admins can build data apps, with an AI coding agent, and each app is code that someone has to maintain.
- An app's questions can't use SQL, explicit joins, or custom columns. See [What a data app can read and write](./build.md#what-a-data-app-can-read-and-write).
- Data apps don't have subscriptions, alerts, public links, or guest embeds. See [What data apps don't have](#what-data-apps-dont-have).

You can also build an app outside Metabase on Metabase's [MCP server](../ai/mcp.md) or [API](../api.html). Then you host the app, and you decide how it signs people in and which data it can reach. With a data app, Metabase does both, and you can see what each app reads, writes, and runs in [Data Studio](./manage.md) and [Monitor](../monitor/data-app-analytics.md).

## Data that an app can use

- **Read data from any database that Metabase connects to.** One app can read published tables from several databases. A read-only connection is enough for an app that only shows data.
- **Write data to PostgreSQL and MySQL.** To add, edit, or delete rows, the database needs [data actions turned on](../data-modeling/data-actions.md#turn-on-data-actions-for-a-database).
- **Get data from other sites.** For data that isn't in a database that Metabase connects to, like a SaaS tool's API, you can load the data into your data warehouse, or [let the app fetch it from the site](./build.md#let-an-app-fetch-data-from-other-sites).

## Who can open a data app

Each person who opens an app needs a Metabase account, and needs to be in a group that you [add to the app](./manage.md#choose-who-can-open-an-app). Data apps don't have public links, and you can't embed them with [guest embeds](../embedding/guest-embedding.md). To show an app to people in your own product, [embed the app](../embedding/data-app.md) with SSO.

## What data apps don't have

Data apps don't have alerts or dashboard subscriptions, and a subscription can't send a data app. For emails and Slack messages on a schedule, use [dashboard subscriptions](../dashboards/subscriptions.md) or [alerts](../questions/alerts.md).

## [Getting started with data apps](./getting-started.md)

Build your first app, step by step. You need only your production Metabase.

## [Build a data app](./build.md)

What you need to build an app, how an AI coding agent builds and changes it with the Metabase CLI, where to keep the app's source code, and how to ship the app to production with Git.

## [Manage data apps](./manage.md)

See what each app reads and writes, make apps live or drafts, choose which groups can open them, and see how people open them.

## [Data app analytics](../monitor/data-app-analytics.md)

See the questions and actions that your apps run, who runs them, and what fails.
