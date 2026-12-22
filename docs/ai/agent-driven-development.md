---
title: Agent-driven development
summary: "Use a coding agent and the Metabase CLI to create Metabase content, then version that content as YAML files with Git integration."
redirect_from:
  - /docs/latest/ai/file-based-development
---

# Agent-driven development

{% include plans-blockquote.html feature="Agent-driven development" %}

Now that we have actual genies, you can just ask the genies to create the content for you (call it "lamp-rubbing development").

Give an agent the [Metabase CLI](../installation-and-operation/metabase-cli.md), and it can create content for you. But since LLMs can be unpredictable, we recommend developing content in a dev instance of Metabase, then using [Git integration](../data-modeling/semantic-layer/git-integration.md) to get your changes into production.

With this set up, a typical workflow using an agent with a development instance of Metabase would be:

1. Prompt the agent with `/metabase-cli Create a dashboard based on the sales table.`
2. Agent creates questions and a dashboard.
3. Ask the agent to write tests for the content, like the metrics and segments that the dashboard uses.
4. View the dashboard in your dev instance.
5. Iterate either in your Metabase or via the agent until you're happy with the dashboard.
6. Use Git integration to push your changes to a repo.
7. Create a PR.
8. Merge the changes.
9. Once merged, your production Metabase pulls in the changes via Git integration.

## The agent-driven development toolkit

To develop your Metabase content with an agent, we've put together a set of tools.

- A Metabase instance to use for development.
- [**Metabase CLI**](../installation-and-operation/metabase-cli.md): a command-line client (`mb`) your agent uses to create content directly in your Metabase. Use the CLI with the [`/metabase-cli` skill](https://github.com/metabase/agent-skills/tree/main/skills/metabase-cli).
- [**Metabase Representation Format**](https://github.com/metabase/representations): the YAML schema and spec for every Metabase entity (questions, dashboards, collections, transforms, and so on). This is the format your content takes once you version it as files.
- [**Git integration**](../data-modeling/semantic-layer/git-integration.md): push content from a development Metabase into a git repo, and pull it into a production Metabase that publishes from Git.
- [**Tests**](../data-modeling/tools/tests.md): checks that your agent writes to make sure that your metrics, segments, measures, data actions, and transforms return what you expect.

## Initial setup

Some things to put into place to get a workflow going:

1. [Set up a development Metabase](#set-up-a-development-metabase)
2. [Set up a repository to version your YAML files](#set-up-a-repository-to-version-your-yaml-files)
3. [Install and authenticate the Metabase CLI](#install-and-authenticate-the-metabase-cli)
4. [Add the agent skill](#add-the-agent-skill)

Once you have these set up, you can step through the example workflow.

### Set up a development Metabase

1. Set up a Metabase instance to check your work before pushing changes to production. This Metabase should connect to the same data warehouse(s) your production Metabase connects to. A [config file](../configuring-metabase/config-file.md) will come in handy here.

2. Make sure the agent can log in as an admin, so it can create content and work with Git integration. The CLI can sign in through your browser with an admin account. If you'll run the CLI from a script, create an [API key](../people-and-groups/api-keys.md#create-an-api-key) in this development Metabase and assign it to the Admin group.

3. We also recommend turning off the sample content and usage analytics, so they don't pollute the data model. If you're using a [docker compose file](../installation-and-operation/running-metabase-on-docker.md), add these [environment variables](../configuring-metabase/environment-variables.md):

```
MB_LOAD_SAMPLE_CONTENT: "false"
MB_INSTALL_ANALYTICS_DATABASE: "false"
```

### Set up a repository to version your YAML files

Create a new git repository for your Metabase content. You'll point Git integration at this repo when you configure it, and clone the repo locally to review changes and open pull requests.

### Install and authenticate the Metabase CLI

Install the [Metabase CLI](../installation-and-operation/metabase-cli.md) globally:

```
npm install -g @metabase/cli
```

Then authenticate it against your development Metabase:

```
mb auth login --url your-metabase-url-here
```

The CLI offers to open your Metabase in a browser so you can sign in and approve the CLI. On versions before Metabase 62.3.3, or if you pick **With an API key** at the prompt, paste the API key you created in your development Metabase. Check out [Authenticate the CLI](../installation-and-operation/metabase-cli.md#authenticate-the-cli) for details.

### Add the agent skill

Add the [`/metabase-cli` skill](https://github.com/metabase/agent-skills/tree/main/skills/metabase-cli) to your agent so it knows how to use the CLI to create content directly in your Metabase:

```
npx skills add metabase/agent-skills --skill metabase-cli -a claude-code
```

For other ways to install the skill, check out [The metabase-cli skill](../installation-and-operation/metabase-cli.md#the-metabase-cli-skill).

## Example prompts

These examples assume you've completed the [Initial setup](#initial-setup). Run the `/metabase-cli` skill and give the agent a structured request. The agent will run CLI commands to create the content directly in your development Metabase:

```
/metabase-cli Create a new dashboard called "Support overview". Add questions showing total ticket volume, open tickets, and average satisfaction rating.
```

Or, depending on how capable your model is, try a more open-ended request:

```
/metabase-cli Analyze our support data. Look at the tickets, customers, and interactions tables, and build a dashboard that gives an overview of our team's support workload.
```

The agent writes the CLI commands and creates the questions and dashboard for you—just describe what you want.

## Example workflow

### 1. Configure Git integration on both Metabase instances

In your development Metabase, [set Git integration to **Read-write**](../data-modeling/semantic-layer/git-integration.md#setting-up-git-integration) pointed at your repo.

Set Git integration in your production Metabase to **Read-only**, pointed at the same repo.

### 2. Create a worktree from the Metabase UI

In your development Metabase, [create a worktree](../data-modeling/semantic-layer/worktrees.md#create-a-worktree) for a new branch, like `feature/support-dashboard`. Metabase checks out the worktree for you. Your local Git checkout doesn't change which branch Metabase pushes to and pulls from.

### 3. Ask the agent to create content

Run the `/metabase-cli` skill and prompt the agent to build your questions and dashboards in a [synced collection](../data-modeling/semantic-layer/git-integration.md#syncing-other-collections). The agent creates the content directly in your development Metabase.

### 4. Ask the agent to write tests for the content

Ask the agent to write [tests](../data-modeling/tools/tests.md) for the items that your content depends on, like metrics, segments, and transforms. A test runs an item on a few rows of test data and checks the result, so you find out when a later change breaks the item. For example:

```text
/metabase-cli Write a test for the Open tickets segment. Check that the segment keeps open tickets, and leaves out closed and resolved tickets. Run the test and fix the test until it passes.
```

The agent creates the tests in your development Metabase. Git integration pushes the tests to your repo along with the items that they test. Tests need some database setup first. See [Prerequisites and permissions for tests](../data-modeling/tools/tests.md#prerequisites-and-permissions-for-tests).

### 5. Verify the content in your development Metabase

Open your development Metabase and confirm the dashboard renders correctly and the questions return expected results. Make any changes you want, either in the UI or via the agent.

### 6. If you make any changes in your Metabase, push the new content to the branch

To commit the work, [push the change from your Metabase](../data-modeling/semantic-layer/git-integration.md#committing-and-pushing-your-changes). If you don't push your changes from your Metabase to your repo, you could lose work the next time you pull changes into that Metabase.

### 7. Open a pull request

Open a pull request so your team can review the YAML diff. They can also use Git integration to pull the branch into a development Metabase and see the changes live.

To test the branch before you merge it, run this command in your local checkout of the branch:

```sh
mb ci run --base main
```

The CLI runs the tests of every item that the branch changed, on your development Metabase, and checks all the content in that Metabase for broken references. You can run the same command in your CI, against a Metabase that holds the branch's content.

### 8. Merge the PR so production picks up the changes

If [automatic pulls](../data-modeling/semantic-layer/git-integration.md#pulling-changes-automatically) are on, your production Metabase pulls the new main branch automatically on its next interval.

## Undoing the agent's changes

Since the agent uses the CLI to create content directly in Metabase, to undo changes, you could either:

- **Revert to a commit and pull changes**: Revert to a previous commit, and pull that commit into your Metabase. Pulling that commit would overwrite any changes you or the agent had made.
- **Update Metabase and push changes**: Edit or archive the content in your Metabase (either manually or via an agent with the CLI), and push the changes to your repo. You may want to pick this approach if you want to keep some, but not all of the changes made by the AI, or if you've made additional changes via Metabase's handy UI that you want to keep.

## Further reading

- [Git integration](../data-modeling/semantic-layer/git-integration.md)
- [Metabase CLI](../installation-and-operation/metabase-cli.md)
- [Tests](../data-modeling/tools/tests.md)
- [Data apps](../data-apps/start.md): custom apps that your agent builds on your semantic layer, and ships with Git integration.
- [Metabase Representation Format](https://github.com/metabase/representations)
- [Agent skills](https://github.com/metabase/agent-skills)
- [MCP server](./mcp.md): for agents that need live metadata lookups outside the agent-driven workflow.
