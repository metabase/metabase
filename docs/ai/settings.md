---
title: AI settings
summary: Connect an AI provider and configure AI settings, including Metabot, collections, and tips for improving performance.
redirect_from:
  - /docs/latest/ai/sql-generation
---

# AI settings

_Admin > AI_

To limit _who_ can use [Metabot](./metabot.md), see [AI controls](./usage-controls.md).

## Enable AI features

AI features work on both Metabase Cloud and self-hosted Metabases. Connecting your own AI provider doesn't require a paid Metabase plan. To turn AI features on:

1. Go to **Admin > AI**.
2. In **Connect to an AI provider**, click **Add a provider**.
3. Pick a provider and fill in its credentials. See [Choose AI provider](#choose-ai-provider).
4. Click **Connect**.
5. Configure [Metabot](#configure-metabot) and the other AI features below.

## Choose AI provider

_Admin > AI_

You pick which AI providers Metabase can use:

- If you're **self-hosting Metabase** and want to use Metabot, you'll need to [connect to an AI provider](#connect-to-an-ai-provider) with your own credentials.
- On **Metabase Cloud**, you can [connect to an AI provider](#connect-to-an-ai-provider) with your own credentials, [use the Metabase AI service](#metabase-ai-service), or both.

The providers you set up here power Metabase's built-in AI features. The [MCP server](mcp.md#turn-the-mcp-server-on-or-off) doesn't use them; your MCP client brings its own model.

### Metabase AI service

On Metabase Cloud, you can have us manage the AI for you with our AI service.

Metabase's AI service is a good option if you don't have a preferred AI provider, or if you want to manage all your Metabase AI costs through Metabase. We (Metabase the company) select the models for you. We use internal benchmarks to determine which AI models work best for different tasks, and we're constantly iterating to improve performance.

If you use Metabase's AI service, you'll get charged based on token usage (in addition to your regular Metabase Cloud subscription fee). See [Pricing](https://www.metabase.com/pricing).

To use the Metabase AI service for Metabot:

1. Go to **Admin > AI**.
2. Click **Add a provider**, then pick **Metabase AI service**.
3. Agree to the terms of service.
4. Click **Connect**.

To remove the service: click the **...** next to **Metabase AI service** in the provider list, then click **Remove**.

### Connect to an AI provider

You can use your own credentials with any [supported AI provider](./providers.md). Most take an API key, but not all: Amazon Bedrock takes an AWS access key pair, and Google Gemini Enterprise a service account key file or an OAuth token.

To connect a provider with your own credentials:

1. Go to **Admin > AI**.
2. Click **Add a provider**.
3. Pick your provider.
4. Enter your credentials. Most providers only need an **API key**. The **Where do I find this?** link opens your provider's key management page in a new tab. For what each provider needs, see [AI providers](./providers.md).
5. Click **Connect**.

If you've already copied a key, one neat thing: just paste the key anywhere on the provider grid, and Metabase selects the matching provider and fills in the key for you. Check to make sure the provider matches.

Once the connection saves, its models show up in the **Models** card, where you pick which model each AI feature runs on. See [Pick the model each AI feature runs on](#pick-the-model-each-ai-feature-runs-on).

### Connect more than one provider

You can connect as many providers as you want. Once you've added your first one, the card is titled **AI providers** and the button reads **Add another provider**.

You can add more than one connection of the same type, like two Anthropic keys or two Azure deployments. Give each connection its own name so you can tell them apart: click **Advanced settings** in the connect form and fill in **Display name**. That name labels the connection in the **Default model** and **Mini model** dropdowns, so "Anthropic" and "Anthropic (evals)" can sit side by side.

The one exception is the [Metabase AI service](#metabase-ai-service), which you can only connect once.

### Edit or remove a provider connection

Each connection in the list has a **...** menu:

- **Edit**: change the connection's display name, credentials, or API base URL. You don't have to retype the API key. Metabase keeps the stored key unless you replace it.
- **Remove**: delete the connection and its saved credentials. If your **Default model** came from that connection, Metabase switches it to a model from one of your remaining connections, or reports Metabot as unconfigured if there aren't any. A **Mini model** you'd picked from that connection goes back to being derived from your default model.

The [Metabase AI service](#metabase-ai-service) connection only offers **Remove**, since there are no credentials of your own to edit.

### Connection errors and warnings

If one connection's credentials stop working, only that connection reports an error.

A connection that's missing a required setting shows a warning icon, and Metabot can't use the connection until you fill in the setting.

### Set provider credentials with environment variables

If you're self-hosting, you can configure a provider with [environment variables](../configuring-metabase/environment-variables.md) instead of the admin UI. These connections will show up in the list as read-only, along with the variable that set the connection.

An environment variable can also override a single field of a connection you manage in the UI. The variables apply to the connection whose key matches the provider type, which is normally the first connection you added for that provider. For example, if you set only [`MB_LLM_ANTHROPIC_API_BASE_URL`](../configuring-metabase/environment-variables.md#mb_llm_anthropic_api_base_url), the base URL comes from the environment, and the rest of the connection stays editable.

For Ollama and OpenAI-compatible connections, the credentials and the address have to come from the same place. For example, if [`MB_LLM_OLLAMA_API_BASE_URL`](../configuring-metabase/environment-variables.md#mb_llm_ollama_api_base_url) points a connection at a different server (such as Ollama Cloud at `https://ollama.com/v1`), Metabase won't send an API key entered in the UI there: set [`MB_LLM_OLLAMA_API_KEY`](../configuring-metabase/environment-variables.md#mb_llm_ollama_api_key) too.

To put the whole list under environment control, set [`MB_LLM_PROVIDERS`](../configuring-metabase/environment-variables.md#mb_llm_providers) to a JSON array of connections. The provider list is then read-only, so manage your connections by editing `MB_LLM_PROVIDERS` and restarting.

On Metabase Cloud, [contact support](https://www.metabase.com/help-premium) if you want environment variables set for your instance.

## Pick the model each AI feature runs on

_Admin > AI_

The **Models** card sets which model each AI feature runs on. It lists the models from each working connection, grouped by connection and labeled with both the connection and the model, like "Anthropic · Claude Sonnet 4.6".

### Default model

Metabot, [AI explorations](./metabot.md#ai-exploration), and [SQL generation](./metabot.md#inline-sql-editing) all run on the **Default model**.

Embedded Metabot runs on the **Default model** too. There's no separate model setting on the **Embedded** tab, so both Metabots use whatever you pick here.

If your default model supports it, you can turn on **Fast mode** to get faster responses from the default model at a higher price per token. Metabase only shows the **Fast mode** toggle for models that support it.

### Mini model

Quick, high-volume tasks run on the **Mini model**, which should be a cheaper, faster model than your default. For example, [formula generation in the summarize sidebar](./metabot.md#generate-formulas-in-the-summarize-sidebar) runs on the mini model.

You don't have to pick a mini model. By default, Metabase uses the fastest model from the same connection as your default model. Some providers don't offer a smaller model; in those cases, the mini model falls back to your default model.

## Configure Metabot

_Admin > AI_

![Metabot settings](https://cdn.metabase.com/docs/36b53ad149ce445ca57c61384fa540d9cf91c4a929d776b2ffa66e5ebeea44eb/ai-settings.png)

The **Metabot settings** card has two tabs, **Internal** and **Embedded**, so you can configure Metabot in different contexts. Each tab has its own enable toggle, verified or curated content setting, allowed collection, and prompt suggestions.

### Enable Metabot

_Internal tab._

Toggle [Metabot](./metabot.md) on or off for your Metabase. Metabot is enabled by default.

When enabled, Metabot is available to help people create questions, analyze data, and answer questions about your data. When disabled, the Metabot icon and keyboard shortcuts are hidden. To scope Metabot to specific user or tenant groups, or to cap token usage, see [AI controls](./usage-controls.md).

Toggling off Metabot only turns off in-app Metabot features. People can still use the [MCP server](./mcp.md) and [Agent API](./agent-api.md) if those are enabled.

### Allow Metabot to read query results

_Internal tab._

This setting determines whether Metabot can run queries and read their _results_, so Metabot can answer questions about values in the results.

Metabot runs queries with the permissions of the person asking, and may send the result rows to your AI provider in order to respond to a prompt.

When this setting is off, Metabot can still build queries and charts for you, but it can't read their results.

Metabot in Slack and in embedded apps doesn't read query results, regardless of this setting.

See [AI privacy](./privacy.md#by-default-metabot-sends-query-results-to-the-ai-provider).

If [`MB_METABOT_QUERY_EXECUTION_ENABLED`](../configuring-metabase/environment-variables.md#mb_metabot_query_execution_enabled) is set, the toggle shows its value and is locked.

### Enable Embedded Metabot

_Embedded tab._

The **Enable Embedded Metabot** toggle turns embedded Metabot on or off. The toggle affects both full-app embeds and modular embeds.

- [Full-app embedding](../embedding/full-app-embedding.md): The Metabot icon and keyboard shortcuts are only available when Metabot is enabled. Turning off Embedded Metabot will hide these icons and disable the keyboard shortcuts.
- [Modular embedding](../embedding/modular-embedding.md): The toggle doesn't add Metabot anywhere; you have to explicitly include a chat component (like the SDK's [`MetabotQuestion`](../embedding/ai-chat.md)) in your application. If, however, you've added a component, and you turn off the Embedded Metabot toggle, your chat component will stop working, so you should also remove or hide the component in your application.

### Verified or curated content

{% include plans-blockquote.html feature="Verified or curated content" %}

_Available on both the Internal and Embedded tabs, configured independently._

When turned on, Metabot only uses content that's [verified](../exploration-and-organization/content-verification.md), in an [official collection](../exploration-and-organization/collections.md#official-collections), or published to the [Library](../data-modeling/semantic-layer/library.md). Published tables only count if their [visibility layer](../data-modeling/metadata/managing-tables.md#visibility-layer) is **Final**.

If you use [Git integration](../data-modeling/semantic-layer/git-integration.md) with **Mark synced content as official** turned on, synced content replaces verified items and Official collections as your official content. Metabot then uses only synced content and content published to the Library. It doesn't use verified items or items in Official collections unless they're also synced. See [Marking synced content as official](../data-modeling/semantic-layer/git-integration.md#marking-synced-content-as-official).

### Collection for natural language querying

_Internal tab._

Select a collection (including its subcollections) to limit which collections Metabot searches during [AI exploration](../ai/metabot.md#ai-exploration). Click **Pick a different collection** to change the selection.

This setting affects conversations started from **+ New > AI exploration**, and the models and metrics **Ask Metabot** uses in [documents](../documents/introduction.md).

People can still @-mention items outside of this collection when prompting in AI exploration. Metabot can also see the person's current context (for example, Metabot will know about the dashboard they're currently viewing, even if the dashboard is outside the selected collection).

### Collection Embedded Metabot can use

_Embedded tab._

If you're embedding the Metabot component in an app, you can point embedded Metabot at a different collection to use for creating queries. Click **Pick a different collection** to choose the collection (and its subcollections) that embedded Metabot searches for metrics, models, and saved questions.

Picking **Our analytics** is the same as picking no collection at all, so pick something narrower if you want the scoping to do anything. And once you set a collection, tables drop out of embedded Metabot's search results, so pick a collection with the metrics and models you want people building on.

This setting narrows where embedded Metabot searches; it's _not_ a substitute for setting permissions. Embedded Metabot can still read and query anything the person using it has permissions for. Embedded Metabot can also see the items that person viewed recently, whichever collection those live in. Restricting Metabot to [verified or curated content](#verified-or-curated-content) narrows those recent items to verified, official, and [Library](../data-modeling/semantic-layer/library.md) content, but it doesn't confine them to the collection you picked. To control what data people can get to in an embed, set [data permissions](../permissions/embedding.md). See also [Set up AI chat in Metabase](../embedding/ai-chat.md#set-up-ai-chat-in-metabase).

### Prompt suggestions

_Available on both the Internal and Embedded tabs, configured independently._

When people open a new Metabot chat, Metabase shows a few suggested prompts based on popular models and metrics in your instance.

Click **Regenerate suggested prompts** to generate a fresh set of prompts. You can also run individual prompts to test Metabot's answers, or delete prompts that aren't useful. The Internal and Embedded tabs each maintain their own set of suggestions, so regenerating on one tab doesn't affect the other.

## Disable all AI features

The **Disable all AI features** toggle at the bottom of the AI features page is a master kill switch. When turned on, it hides all AI features across your instance — Metabot, inline SQL generation, the MCP server, the Agent API, and any embedded chat components — regardless of the individual toggles above.

Use this toggle for an instance-wide shut-off without having to disconnect your provider or change each feature's own toggle. To bring AI features back, turn off **Disable all AI features**. Metabase restores your previous configuration.

For more granular options, check out [AI usage controls](./usage-controls.md).

## Configure AI with environment variables

On self-hosted Metabases, you can also set these settings with [environment variables](../configuring-metabase/environment-variables.md).

| Setting                                                                      | Environment variable                                                                                                                         |
| ---------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| [Provider connections](#set-provider-credentials-with-environment-variables) | [`MB_LLM_PROVIDERS`](../configuring-metabase/environment-variables.md#mb_llm_providers)                                                      |
| [Default model](#default-model)                                              | [`MB_LLM_METABOT_PROVIDER`](../configuring-metabase/environment-variables.md#mb_llm_metabot_provider)                                        |
| [Fast mode](#default-model)                                                  | [`MB_LLM_FAST_MODE`](../configuring-metabase/environment-variables.md#mb_llm_fast_mode)                                                      |
| [Mini model](#mini-model)                                                    | [`MB_LLM_MINI_MODEL`](../configuring-metabase/environment-variables.md#mb_llm_mini_model)                                                    |
| [Enable Metabot](#enable-metabot)                                            | [`MB_METABOT_ENABLED`](../configuring-metabase/environment-variables.md#mb_metabot_enabled)                                                  |
| [Allow Metabot to read query results](#allow-metabot-to-read-query-results)  | [`MB_METABOT_QUERY_EXECUTION_ENABLED`](../configuring-metabase/environment-variables.md#mb_metabot_query_execution_enabled)                  |
| [Enable Embedded Metabot](#enable-embedded-metabot)                          | [`MB_EMBEDDED_METABOT_ENABLED`](../configuring-metabase/environment-variables.md#mb_embedded_metabot_enabled)                                |
| [Disable all AI features](#disable-all-ai-features)                          | [`MB_AI_FEATURES_ENABLED`](../configuring-metabase/environment-variables.md#mb_ai_features_enabled) (set to `false` to turn off AI features) |

## Tips for making the most of Metabot

The best thing you can do to improve Metabot's answers is to prep your data like you would for a new (human) hire: describe your tables, columns, models, and metrics, define company terms in the glossary, and mark foreign keys.

For what to change and how each change affects Metabot, see [Configure Metabot context](./configure-metabot-context.md).

## Metabot permissions are Metabase permissions

Metabot inherits the permissions of the person it's chatting with, so you don't need to set permissions specifically for Metabot. Whenever someone uses Metabot, Metabot can only see what that person has permissions to see and do.

In other words, to restrict what data Metabot can see for each person, simply apply [data](../permissions/data.md) and [collection](../permissions/collections.md) permissions to their groups as you would normally, and those permissions will apply to their use of Metabot as well.

## Viewing Metabot usage

If you're using the Metabase AI service, you can see how many Metabot requests people have made this month by going to **Admin > AI**.

If you aren't logged into the [Metabase Store](https://www.metabase.com/docs/latest/cloud/accounts-and-billing), you'll need to log in to the store before you can view the usage. Once logged in to the store, go back to your Metabase and view the license page.

If you're using your own provider credentials, you can track usage and costs through that provider's dashboard.

On Metabase Pro/Enterprise, you also get access to detailed [AI usage auditing](usage-auditing.md) with detailed breakdown of AI usage by user, tool, feature etc.

## Further reading

- [Using Metabot](metabot.md)
- [Configure Metabot context](configure-metabot-context.md)
- [Supported AI providers](providers.md)
- [MCP server](mcp.md)
- [AI privacy](privacy.md)
- [AI access and usage controls](usage-controls.md)
- [AI usage auditing](usage-auditing.md)
- [Metabot customization](customization.md)
- [Metabot system prompts](system-prompts.md)
