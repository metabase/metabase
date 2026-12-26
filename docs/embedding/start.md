---
title: Embedding overview
summary: Put dashboards, charts, the query builder, and AI chat in your app with modular embedding, the SDK, full app embedding, or public embeds, and secure them.
redirect_from:
  - /docs/latest/embedding
---

# Embedding overview

You can use Metabase as a BI tool for your own team, or embed Metabase in your app so your customers can explore their own data.

## [Introduction](./introduction.md)

What is embedding, and how does it work?

## [Modular embedding](./modular-embedding.md)

Embed individual dashboards, questions, or the query builder in your app with an interactive wizard and simple drop-in script, with minimal or no coding required. Control component UI and theming. Integrate your app's auth with Metabase SSO.

If you're on Metabase OSS or Starter, you can only embed components without SSO. See [Guest embeds](./guest-embedding.md).

### [Modular embedding SDK](./sdk/introduction.md)

With the Modular embedding SDK, you can embed individual Metabase components with React (like standalone charts, dashboards, the query builder, and more). You can manage access and interactivity per component, and you have advanced customization for seamless styling.

### [Modular embedding SDK quickstart](./sdk/quickstart.md)

Jump to a SDK quickstart with a sample React application.

### [Modular embedding components](./components.md)

A map of the components you can embed, with links to each component's docs.

### [Embed a dashboard](./dashboard.md)

Embed a dashboard, view-only or interactive, with web components or the React SDK. Let people edit and create dashboards from your app.

### [Dashboard component reference](./dashboard-reference.md)

Every `<metabase-dashboard>` attribute, the `StaticDashboard`, `InteractiveDashboard`, and `EditableDashboard` props, and the `dashboardCardMenu` plugin.

### [Embed a chart](./chart.md)

Embed a single chart, view-only or interactive, with web components or the React SDK.

### [Embed the query builder](./query-builder.md)

Embed Metabase's visual query builder or SQL editor, so people can build and save their own questions.

### [Question component reference](./question-reference.md)

Every `<metabase-question>` attribute, the `StaticQuestion` and `InteractiveQuestion` props, and the components you can use to build your own question layout.

### [Embed a collection browser](./browser.md)

Embed a browsable collection with web components or the React SDK, so people can find and open dashboards and questions themselves.

### [Browser component reference](./browser-reference.md)

Every `<metabase-browser>` attribute and the `CollectionBrowser` props.

### [Embed an AI chat](./ai-chat.md)

Embed an AI chat with web components or the React SDK, so people can ask questions of their data in natural language.

### [Embed a data app](./data-app.md)

Embed a data app with web components or the React SDK, and give people access with groups.

### [Embedding parameters](./parameters.md)

Set, control, hide, and lock dashboard filters and SQL variables in embedded dashboards and charts, with web components or the React SDK.

### [Parameters reference](./parameters-reference.md)

Which attribute or prop to use for each task, how web components parse parameter attributes, the value formats each filter type accepts, and the rules for params in a signed token.

### [Configure your embeds](./config.md)

Set the configuration that every embed on a page shares, like your Metabase URL, authentication, language, and theme, with web components or the React SDK.

### [Config reference](./config-reference.md)

Every `defineMetabaseConfig()` setting for web components, and the `MetabaseProvider` props for the React SDK.

### [Guest embedding](./guest-embedding.md)

Guest embedding is a secure way to embed charts and dashboards. Guest embeds are view-only; people won't be able to drill-through charts and tables.

### [Customize loading, error, and empty states](./sdk/loading-and-errors.md)

Replace the React SDK's default loading screen, error screen, and no-results image with your own.

### [Test components that use the SDK](./sdk/testing.md)

Unit test your React components without connecting to a Metabase.

### [Custom visualizations in embeds](./custom-visualizations.md)

Allowlist the custom visualizations that your embedded components can load. Available in modular embeds that use SSO, with web components or the React SDK.

### [Translating embeds](./translations.md)

Upload a translation dictionary to translate questions and dashboards in modular embeds.

## [Full app embedding](./full-app-embedding.md)

Full app embedding allows you to embed full Metabase app in an iframe. Full app embedding integrates with your data permissions to let people slice and dice data on their own using Metabase's query builder.

### [Full app embedding quickstart](./full-app-embedding-quick-start-guide.md)

You'll embed the full Metabase application in your app. Once logged in, people can view a Metabase dashboard in your web app, and be able to use the full Metabase application to explore their data, and only their data.

### [Full app UI components](./full-app-ui-components.md)

Customize the UI components in your full app embed by adding parameters to the embedding URL.

## [Public embeds](./public-links.md)

Admins can also create unsecured public links or embeds of questions and dashboards.

## [Securing embeds](./securing-embeds.md)

How to make sure the right people can see the right data in your embedded Metabase.

## [AI agent resources](./ai-agent-resources.md)

Machine-readable docs and agent skills to help AI coding agents with embedding setup, upgrades, and migrations.
