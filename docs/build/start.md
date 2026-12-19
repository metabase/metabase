---
title: "Building with Metabase"
summary: Build on top of Metabase with the API, the Metabase CLI, AI coding agents, and embedding, and manage your Metabase as code.
---

# Building with Metabase

Metabase has an API, a command-line client, and an MCP server, so you can script it, connect agents to it, and build your own apps on top of it. To work on the Metabase codebase itself, see the [developer guide](../developers-guide/start.md).

## Call the Metabase API

The [API reference](../api.html) lists every endpoint. To authenticate your requests, create an [API key](../authentication/api-keys.md). For breaking changes, see the [API changelog](../developers-guide/api-changelog.md).

To have Metabase send alerts to your app or a third-party service, set up [webhooks](../configuring-metabase/webhooks.md).

## Script Metabase from the command line

The [Metabase CLI](../installation-and-operation/metabase-cli.md) (`mb`) is a command-line client that drives your Metabase over its API. The [command reference](../cli/start.md) covers each `mb` command.

The CLI ships with skills for AI agents, so a coding agent can run the CLI for you. Install the [metabase-cli skill](../installation-and-operation/metabase-cli.md#the-metabase-cli-skill), then describe what you want in plain language, and the agent works out the commands. The bundled skills always match the version of the CLI you're running.

## Build Metabase content with a coding agent

With [agent-driven development](../ai/agent-driven-development.md), a coding agent uses the Metabase CLI to create content in your Metabase, and you version that content as YAML files with Git integration.

To let AI clients search, explore, and query your data, connect them to the [MCP server](../ai/mcp.md).

## Build an app on your data

[Data apps](../data-apps/start.md) are custom apps on your Metabase data that you build with an AI coding agent. A data app has its own pages and layout, and people can add and edit data from it.

## Embed Metabase in your app

To put dashboards, charts, the query builder, and AI chat in your app, use [modular embedding](../embedding/modular-embedding.md). A wizard in Metabase creates a code snippet, and you paste the snippet into your app. If your app uses React, you can use the [modular embedding SDK](../embedding/sdk/introduction.md) instead.

To compare all the ways to embed Metabase, see the [embedding overview](../embedding/start.md).

## Manage your Metabase as code

With [Git integration](../data-modeling/semantic-layer/git-integration.md), your Metabase content lives in a Git repository, as code. Push your changes to Git, review them in pull requests, and ship the merged result, the same way you ship the rest of your code. Git integration is available on Pro and Enterprise plans.

To move content between instances, like from staging to production, export and import it with [serialization](../installation-and-operation/serialization.md).

On self-hosted Pro and Enterprise plans, you can set up people, databases, API keys, and settings from a [configuration file](../configuring-metabase/config-file.md) when Metabase starts.
