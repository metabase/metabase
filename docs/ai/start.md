---
title: "AI in Metabase"
summary: The ways to use AI with Metabase, like Metabot, the MCP server, and the Metabase CLI, and how to set up and control them.
redirect_from:
  - /docs/latest/ai/overview
---

# AI in Metabase

AI in Metabase is optional. You can use Metabase without AI at all. But if you do want to use AI to interact with Metabase, we have you covered.

Here are the different ways to use AI with Metabase:

- [Metabot](#metabot)
- [MCP server](#mcp-server)
- [Metabase CLI](#metabase-cli)
- [Agent-driven development workflow](#agent-driven-development-workflow)

## Metabot

**Best for**: Daily tasks in Metabase, and granular control over people's AI usage.

Metabot is Metabase's built-in AI agent. Metabot can help you with most daily tasks around Metabase, like answering questions about your data, creating queries, generating SQL code, explaining charts, or creating Documents. If you're embedding Metabase into your product, you can get the Metabot agent through the [AI chat component](../embedding/ai-chat.md). See a [non-exhaustive list of things Metabot can do](metabot.md#what-metabot-can-do), as well as its [limitations](metabot.md#current-limitations).

**Controls**: Metabot only sees what the person using it can see. Metabot also comes with additional permission controls and usage limits so that you control who can use which Metabot tools (like chat or SQL generation) and how many tokens they can spend.

**Provider**: Choose from:

- Metabase's own AI service (available as an add-on exclusively for Metabase Cloud)
- Third-party models via your own [provider credentials](settings.md#connect-to-an-ai-provider)

**Plans**: available on all plans. You can only use Metabase's AI service on Metabase Cloud.

See [full docs for Metabot](metabot.md) and [embedded AI chat](../embedding/ai-chat.md).

## MCP server

**Best for**: Asking ad-hoc, ephemeral questions, and combining data from Metabase with data from other tools.

Connect your favorite third-party AI tool, like Claude or Codex, to the Metabase MCP server. MCP servers are designed for answering in-the-moment questions like "hey btw what's our q3 revenue?" Metabase's MCP server is also useful when combined with other MCP servers. For example, you can ask Claude a question about your customers that combines data from Metabase, your CRM, and your support ticket platform.

Compared to the built-in Metabot, the MCP server has a narrower set of tools. See [MCP server tools](mcp-tools.md) for what it can do.

**Controls**: People log in to Metabase to use the MCP server, so the MCP server can only do what their permissions allow. Admins can [turn the MCP server off](mcp.md#turn-the-mcp-server-on-or-off) for everyone. On [Pro and Enterprise plans](https://www.metabase.com/pricing), admins can also [choose which MCP tools each group can use](usage-controls.md#mcp-tools-access).

**Provider**: Requests to Metabase's MCP server are handled by the provider you choose to connect to the MCP server (like Claude or Cursor).

**Plans**: MCP server is available on all plans.

See [full docs for MCP server](mcp.md).

## Metabase CLI

**Best for**: Technical folks who want an AI coding agent to work with Metabase from the terminal.

The [Metabase CLI](../installation-and-operation/metabase-cli.md) (`mb`) is a command-line client that reads and writes Metabase content (questions, dashboards, collections, transforms, and more) over the Metabase API. You can run the CLI yourself, but it's built for AI coding agents like Claude Code. Add the [metabase-cli skill](../installation-and-operation/metabase-cli.md#the-metabase-cli-skill) to your agent, describe what you want in plain language, and the agent works out the commands.

**Controls**: The CLI logs in to Metabase as a person (through the browser) or with an [API key](../authentication/api-keys.md), so it can only do what that person's or key's permissions allow. On [Pro and Enterprise plans](https://www.metabase.com/pricing), admins can see who uses the CLI and what it does in [CLI analytics](../monitor/cli-analytics.md).

**Provider**: Everything is handled by your coding agent of choice.

**Plans**: The CLI works with Metabase 58 and later on all plans. Some commands, like [`mb git-sync`](../cli/git-sync.md), need a Pro or Enterprise plan.

See [full docs for the Metabase CLI](../installation-and-operation/metabase-cli.md).

## Agent-driven development workflow

**Best for**: Developers creating stuff that other people will use.

Use a coding agent like Claude Code with the Metabase CLI to create Metabase content, then version that content as YAML files with [Git integration](../data-modeling/semantic-layer/git-integration.md).

**Controls**: Only admins can sync content to Metabase instances.

**Provider**: Everything is handled by your coding agent of choice.

**Plans**: Agent-driven development requires a Pro or Enterprise plan.

See [full docs for agent-driven development](./agent-driven-development.md).

## Further reading

- [Supported AI providers](./providers.md): The AI providers Metabase can connect to, the credentials each one needs, and the models each one offers.
- [AI privacy](./privacy.md): What data Metabase sends to AI providers and MCP clients, and what Metabase collects.
- [AI customization](./customization.md): Customize Metabot's name, icon, and illustrations.
- [AI system prompts](./system-prompts.md): Add standing instructions for Metabot's tools.
- [Metabot in Slack](./metabot-slack.md): Chat with Metabot directly in Slack — ask questions, get charts, and manage subscriptions without leaving Slack.
- [AI usage auditing](./usage-auditing.md): See how people are using the AI features in your Metabase.
- [Agent API](./agent-api.md): A deprecated REST API for building headless, agentic BI applications on top of Metabase's semantic layer. Use the MCP server instead.
