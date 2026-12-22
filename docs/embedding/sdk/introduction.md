---
title: Modular embedding SDK
summary: Embed individual Metabase components in your React app, with access control per component and deep styling customization.
redirect_from:
  - /docs/latest/embedding/sdk
---

# Modular embedding SDK

{% include plans-blockquote.html feature="Modular embedding SDK" sdk=true %}

With the modular embedding SDK, you can embed individual Metabase components with React (like standalone charts, dashboards, the query builder, and more). You can manage access and interactivity per component, and you have advanced customization for seamless styling.

## Example apps built with the modular embedding SDK

To give you an idea of what's possible with the SDK, we've put together example sites at [metaba.se/sdk-demo](https://metaba.se/sdk-demo). Navigate between different shop websites. Check them out and poke around their products and analytics sections, as well as the New Question and New Dashboard options.

![Pug and play example app built with modular embedding SDK](https://cdn.metabase.com/docs/a9b1980ab8f2c8d33bad4c1c59ccc5601703fedfeee7af7db73f3fea60670744/pug-and-play.png?w=2826&h=1836)

Here's the [Shoppy source code](https://github.com/metabase/shoppy).

## Modular embedding SDK playground

![Modular embedding SDK playground](https://cdn.metabase.com/docs/1c75197c4f1be141daa79b04749936f7d1c6d3e417615f8528fc3fb44dc93e9d/embedding-sdk-playground.png?w=3014&h=2320)

Try out the SDK in the [Modular embedding SDK playground](https://sdk-playground.metabase.com/), no setup required. The playground lets you experiment with components, theming, and interactivity in your browser.

## Modular embedding SDK prerequisites

- React 19.2 or later, starting with Metabase 66. If your app uses React 18 or earlier, the SDK displays an error. To use React 18, use [Metabase 64 LTS](https://www.metabase.com/version-support).
- Nodejs 20.x or higher.
- Metabase version 1.52 or higher.

## Quickstarts

The best way to get started with Modular embedding SDK depends on what you already have:

- You have an app and a Metabase instance: go to [main quickstart](./quickstart.md)
- You have an app but no Metabase: go to [quickstart with CLI](./quickstart-cli.md)
- You don't have an app: go to [quickstart with a sample React app](./quickstart-with-sample-app.md)

## Installation

To use the SDK, you'll need to enable the SDK in Metabase, and install the SDK in your React app.

### Enable the SDK in Metabase

1. Go to **Embedding hub > Security**.
2. Toggle on **Modular embedding React SDK**.
3. In **Cross-Origin Resource Sharing (CORS)**, enter the origins for your website or app where you want to allow SDK embedding, separated by a space. Localhost is automatically included, unless you've blocked it with the [`MB_DISABLE_CORS_ON_LOCALHOST`](../../configuring-metabase/environment-variables.md#mb_disable_cors_on_localhost) environment variable.

On self-hosted Metabases, you can also set allowed origins with the environment variable [`MB_EMBEDDING_APP_ORIGINS_SDK`](../../configuring-metabase/environment-variables.md#mb_embedding_app_origins_sdk), or in the [config file](../../configuring-metabase/config-file.md).

### Install the SDK in your React application

Install the SDK Package matching your Metabase major with the `@{major}-stable` dist-tag, so the package's TypeScript types and exported components stay in sync with your instance's SDK Bundle:

```bash
npm install @metabase/embedding-sdk-react@60-stable
```

or with Yarn:

```bash
yarn add @metabase/embedding-sdk-react@60-stable
```

On **Metabase 56 or earlier**, the SDK major _must_ match your Metabase major. On **Metabase 57 and later**, you can also install without a dist-tag to track the latest published SDK major.

See [SDK versions](./version.md) for more on compatibility.

### Resolving `@types/react` version mismatches

In rare scenarios, the modular embedding SDK and your application may use different major versions of `@types/react`, causing TypeScript conflicts.

To enforce a single `@types/react` version across all dependencies, add an `overrides` (npm) or `resolutions` (Yarn) section to your `package.json` and specify the `@types/react` version your application uses.

#### npm set @types/react version

```json
{
  "overrides": {
    "@types/react": "..."
  }
}
```

#### Yarn set @types/react version

```json
{
  "resolutions": {
    "@types/react": "..."
  }
}
```

## Architecture

Starting with Metabase 57, the SDK consists of two parts:

- **SDK Package** – The `@metabase/embedding-sdk-react` npm package is a lightweight bootstrapper library. Its primary purpose is to load and run the main SDK Bundle code.
- **SDK Bundle** – The full SDK code, served directly from your self-hosted Metabase instance or Metabase Cloud, and it's a part of Metabase. This ensures that the main SDK code is always compatible with its corresponding Metabase instance.

## Developing with the modular embedding SDK

Start with one of the quickstarts, then see these pages for more info on components, theming, and more.

- [Authentication](../authentication.md)
- [Embed a chart](../chart.md)
- [Embed an AI chat](../ai-chat.md)
- [Embed a dashboard](../dashboard.md)
- [Actions](./actions.md)
- [Appearance](../appearance.md)
- [Embed a collection browser](../browser.md)
- [Custom visualizations](../custom-visualizations.md)
- [Plugins](./plugins.md)
- [Configure your embeds](../config.md)
- [Customize loading, error, and empty states](./loading-and-errors.md)
- [Test components that use the SDK](./testing.md)
- [Versioning](./version.md)
- [Notes on Next.js](./next-js.md)

## Modular embedding SDK source code

You can find the [Modular embedding SDK source code in the Metabase repo](https://github.com/metabase/metabase/tree/master/enterprise/frontend/src/embedding-sdk-package).

## Modular embedding SDK on npm

Check out the Metabase Modular embedding SDK on npm: [metaba.se/sdk-npm](https://metaba.se/sdk-npm).

## SDK limitations

The SDK doesn't support:

- Verified content
- Official collections
- Dashboard link cards
- Server-side rendering (SSR)

Other limitations:

- You can only have one dashboard per application page. You can, however, embed multiple questions on the same app page, or use [dashboard tabs](../../dashboards/introduction.md#dashboard-tabs) to create multiple different card layouts on one dashboard.
- If you have Leaflet 1.x as a dependency in your app, you may run into compatibility issues. You can try using Leaflet 2.x instead.

## Issues, feature requests and support

[Bugs](https://github.com/metabase/metabase/issues/?q=is%3Aissue%20state%3Aopen%20label%3AType%3ABug%20label%3AEmbedding%2FSDK) and [feature requests](https://github.com/metabase/metabase/issues/?q=is%3Aissue%20state%3Aopen%20label%3AEmbedding%2FSDK%20label%3A%22Type%3ANew%20Feature%22) are tracked on GitHub.

You can upvote an existing feature request by leaving a thumbs up emoji reaction on the issue. Feel free to leave comments with context that could be useful. [Read more](https://www.metabase.com/docs/latest/troubleshooting-guide/requesting-new-features).

Before creating new issues, please make sure an issue for your problem or feature request doesn't already exist.
To seek help:

- Paid customers can contact our success team through the usual channels.
- People using the open-source edition can post on our [discussion forums](https://discourse.metabase.com/).
