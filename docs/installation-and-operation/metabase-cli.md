---
title: Metabase CLI
summary: "The Metabase CLI (mb) is a command-line client that drives a Metabase instance over its API. Use it yourself, or hand it to an AI agent with the metabase-cli skill."
---

# Metabase CLI

The Metabase CLI (`mb`) is a command-line client for Metabase. `mb` logs in to a Metabase instance and lets you or an AI agent read and write content over the Metabase API: questions, dashboards, collections, transforms, and more.

> Looking for the commands built into the Metabase JAR, like `migrate` or `load-from-h2`? Check out [Metabase JAR commands](./commands.md).

## Requirements

- Node.js 20.6 or later, to install the CLI from npm.
- A Metabase instance on version 58 or later. Some commands need a newer Metabase (for example, browser login needs Metabase 62.3.3 or later).
- A Pro or Enterprise plan for some commands. For example, [`mb git-sync`](../cli/git-sync.md) needs the premium [Git integration](../data-modeling/semantic-layer/git-integration.md) feature.

The [command reference](../cli/start.md) lists the Metabase version and features that each command needs. If your Metabase doesn't support a command, the CLI tells you what's missing.

## Install the CLI

```sh
npm install -g @metabase/cli
```

The binary is `mb`.

To check that the CLI is installed, and to see its commands, run:

```sh
mb --help
```

To update to the latest version later, run [`mb upgrade`](../cli/upgrade.md).

To complete commands, flags, and profile names with the Tab key, [set up Tab completion](../cli/complete.md) for your shell.

## List of commands

See the [Metabase CLI command reference](../cli/start.md) for every command, with its flags and examples. Some commands to start with:

- [`mb search`](../cli/search.md): Find questions, dashboards, collections, and other content.
- [`mb card`](../cli/card.md): Manage questions, models, and metrics.
- [`mb dashboard`](../cli/dashboard.md): Manage dashboards.
- [`mb query`](../cli/query.md): Run a one-off query.
- [`mb transform`](../cli/transform.md): Manage transforms.
- [`mb git-sync`](../cli/git-sync.md): Sync content with a Git repository (Pro and Enterprise plans).

The `list` and `get` commands print text in a terminal, and JSON everywhere else, like in a script. By default, the CLI caps how much they print. To change the format or get the rest of a long list, see [Read and page through output](../cli/guides/output.md).

For the commands that log in from CI, save query results to a file, run a transform and its tests, or check a branch before merging, see [Get common tasks done](../cli/guides/common-tasks.md).

## Authenticate the CLI

Log in once per Metabase instance:

```sh
mb auth login --url https://metabase.example.com
```

The CLI offers to open Metabase in your browser. Sign in with your password or SSO and approve the CLI. The CLI stores a token that refreshes itself, so you never paste a secret. If you'd rather use an API key, pick **With an API key** at the prompt. If the `MB_API_KEY` environment variable is set, the CLI uses that key and skips the browser. This `MB_API_KEY` is read from the machine running the CLI. It's unrelated to the [`MB_API_KEY` environment variable](../configuring-metabase/environment-variables.md#mb_api_key) you can set on your Metabase server, which only guards the `/api/notify` endpoints.

On versions before Metabase 62.3.3, the CLI skips the browser and asks for an [API key](../people-and-groups/api-keys.md#create-an-api-key).

### Log in without a prompt

To log in from a script or CI, give the CLI an API key without putting the key on the command line. There are two ways to do that.

**Set the `MB_API_KEY` environment variable** (for example, from your CI provider's secret store) and run:

```sh
mb auth login --url https://metabase.example.com --profile default
```

**Or pipe the key on stdin** from a file or a secrets manager:

```sh
mb auth login --url https://metabase.example.com --profile default < api-key.txt
```

In both cases, include `--profile` (or set `MB_PROFILE`), naming the profile whatever you like. Without it, the CLI still asks for a profile name when run from a terminal, even though it already has the key.

The key must be a Metabase [API key](../people-and-groups/api-keys.md#create-an-api-key). If stdin isn't a terminal and no key arrives from the flag, stdin, or the environment variable, the CLI stops with "interactive login requires a TTY" rather than prompting.

### Check your login status or log out

To see which account and login method you're using, and your Metabase's version, run:

```sh
mb auth status
```

`mb auth status` shows the result of the CLI's last check, without contacting your Metabase. To test whether your logins still work, run:

```sh
mb auth list
```

To remove stored credentials, run `mb auth logout`. For all of the login commands and their flags, see [`mb auth`](../cli/auth.md).

### Manage more than one Metabase with profiles

Credentials are stored per profile, so you can manage more than one Metabase (like dev and prod Metabases):

```sh
mb auth login --profile prod --url https://prod.example.com
mb auth list
```

Add `--profile <name>` (or `-p <name>`) to any command to run it against that instance.

The CLI stores secrets in your operating system's keychain when it can. If the keychain isn't available, the CLI asks before it stores secrets in a plaintext `profiles.json` file. A login that isn't run in a terminal, like a login from a script, fails instead of asking. To allow the plaintext file for that login, set the `MB_CLI_DISABLE_KEYRING` environment variable to `1`.

## Use the CLI with an AI agent

The CLI is built to be driven by an AI coding agent like Claude Code. Instead of running commands yourself, you install a skill and describe what you want in plain language; the agent works out the commands.

An agent can do whatever its profile's login can do. To keep an agent to the content and data it needs, [give the agent limited access](../cli/guides/limited-agent-access.md) with an API key in a group of its own.

### The metabase-cli skill

The CLI ships with its own agent skills, so the instructions your agent reads always match the version of the CLI it's running. The [metabase-cli skill](https://github.com/metabase/agent-skills/tree/main/skills/metabase-cli) you install tells the agent to load those bundled skills with [`mb skills get`](../cli/skills.md#mb-skills-get).

You can install the skill:

- **From the Metabase agent skills repo**: `npx skills add metabase/agent-skills --skill metabase-cli -a claude-code`
- **As a Claude Code plugin**: `/plugin marketplace add metabase/metabase-cli`, then `/plugin install metabase-cli@metabase`

Once installed, you can run:

```
/metabase-cli Create a dashboard summarizing this month's signups by plan.
```

And your agent will go to work, creating content directly in your Metabase via the `mb` CLI.

## Use the CLI for agent-driven development

Pair the CLI with version control to build content with an agent in a development Metabase, commit the changes, and pull the changes into your production Metabase. Check out [Agent-driven development](../ai/agent-driven-development.md).

## Further reading

- [Metabase CLI command reference](../cli/start.md)
- [CLI analytics](../monitor/cli-analytics.md)
- [@metabase/cli on npm](https://www.npmjs.com/package/@metabase/cli)
- [Metabase CLI source code](https://github.com/metabase/metabase-cli)
- [Agent-driven development](../ai/agent-driven-development.md)
- [Agent skills](https://github.com/metabase/agent-skills)
- [Git integration](../data-modeling/semantic-layer/git-integration.md)
- [Serialization](./serialization.md)
- [Metabase JAR commands](./commands.md)
