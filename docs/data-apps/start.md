---
title: Data apps overview
summary: Build a custom app on your Metabase data with an AI coding agent, with its own pages and layout, and let people add and edit data from it.
---

# Data apps overview

{% include plans-blockquote.html feature="Data apps" is_plural=true %}

Data apps are custom apps that you build on your Metabase data with an AI coding agent. Like dashboards, data apps show your data from your semantic layer. But an app can have any layout and its own pages, and people can add, edit, and delete data from the app. A data app runs with the permissions of the person who opens it, so people see only the Metabase data that they're allowed to see.

## When to use a data app

Use a data app when people need an interface that a dashboard can't give them, like a review queue, a portal with its own pages, or a form that edits rows. For charts and filters on a grid, use a [dashboard](../dashboards/introduction.md), which you can build without an AI coding agent. People can [subscribe](../dashboards/subscriptions.md) to a dashboard, but data apps don't have subscriptions or alerts.

You could also build an app outside Metabase on Metabase's [MCP server](../ai/mcp.md) or [API](../api.html). Then you host the app, and you handle how people sign in to it. A data app runs on your Metabase, which signs people in and shows you [what each app reads and writes](./manage.md#see-what-an-app-reads-and-writes).

An app that only shows data works with any database that Metabase connects to, even over a read-only connection, and one app can use tables from several databases. To add, edit, or delete rows, an app needs a PostgreSQL or MySQL database. Everyone who opens an app needs a Metabase account: apps don't have public links, and you can't embed them with [guest embeds](../embedding/guest-embedding.md). To show an app in your own product, [embed the app with SSO](../embedding/data-app.md).

## [Getting started with data apps](./getting-started.md)

Build your first app, step by step. You need only your production Metabase.

## [Build a data app](./build.md)

What you need to build an app, how an AI coding agent builds and changes it with the Metabase CLI, where to keep the app's source code, and how to ship the app to production with Git.

## [Manage data apps](./manage.md)

See what each app reads and writes, make apps live or drafts, choose which groups can open them, and see how people open them.

## [Data app analytics](../monitor/data-app-analytics.md)

See the questions and actions that your apps run, who runs them, and what fails.
