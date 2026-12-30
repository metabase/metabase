---
title: Embed a data app
summary: Embed a data app in your product with SSO, as a web component or with the React SDK, and give people access to the data app with groups.
---

# Embed a data app

{% include plans-blockquote.html feature="Data apps" is_plural=true %}

A [data app](../data-apps/build.md) is a custom app you build on your Metabase data with an AI coding agent. Describe the data app, let the agent build it, and host it on Metabase. You can give a data app its own layout, pages, and navigation, as well as forms that add, edit, or delete rows in your database.

> In production, you can only embed a data app with [SSO](./authentication.md). You can't embed a data app with [guest embeds](./guest-embedding.md). To try an embedded data app on your computer, you can [use an API key](#try-an-embedded-data-app-on-your-computer-with-an-api-key).

![Data app embedded in a product with the React SDK](https://cdn.metabase.com/docs/4f5da8a97efaf4c8f8090921a51325c1612c5b1b576d18e4c12b76278de81d86/embedded-data-app.png)

Embed a data app when a dashboard or a chart can't give you the interface you want in your product. Otherwise, [embed a dashboard](./dashboard.md) or [embed a chart](./chart.md), which both need less setup.

You embed a data app with [modular embedding](./modular-embedding.md) as a web component or with the React SDK. People sign in to your product, and each person sees only the data their permissions allow.

## Before you start

To embed a data app, you need:

- **A product to embed the data app in:** Your own web app, where people sign in.
- **A data app:** Build one with an AI coding agent, such as Claude Code or Codex. See [Getting started with data apps](../data-apps/getting-started.md).
- **Git integration:** Metabase loads data apps from a Git repository through [Git integration](../data-modeling/semantic-layer/git-integration.md).
- **A development Metabase and a production Metabase:** [Build and review the data app](../data-apps/build.md) on your development Metabase. Your production Metabase then pulls it from the repository.
- **SSO:** Embedded data apps require [JWT or SAML authentication](./authentication.md) in production. Data apps don't support guest embeds.
- **Modular embedding:** Turn it on in **Embedding hub** > **Security**.

## Embed a data app

To get a code snippet for your data app, use the embed wizard:

1. Click the **grid** icon in the upper right, and select **Data studio**.
2. Click **Data apps**, then click the data app.
3. Click the **three dots** next to the data app's name, and click **Embed**.
4. Check the preview, then click **Get code**.
5. Copy the code snippet.

![Embed wizard with a data app selected](https://cdn.metabase.com/docs/0b59c3eb0e1d7e321dc86147078a88e6a36210c0f2c227884712b530193e39cf/data-app-embed-wizard.png)

An embed shows only a live data app. See [Make an app live or a draft](../data-apps/manage.md#make-an-app-live-or-a-draft).

People see the embedded data app only if they're in a group that can open it. See [Give people access to a data app](#give-people-access-to-a-data-app).

### Web component data app

To embed a data app with a web component, add `<metabase-data-app>` to your page:

```html
<script defer src="https://your-metabase.example.com/app/embed.js"></script>
<script>
  function defineMetabaseConfig(config) {
    window.metabaseConfig = config;
  }
</script>
<script>
  defineMetabaseConfig({
    instanceUrl: "https://your-metabase.example.com",
  });
</script>

<metabase-data-app path="store-explorer"></metabase-data-app>
```

### React SDK data app

To embed a data app with the React SDK, render the `DataApp` component:

```tsx
{% include_file "{{ dirname }}/sdk/snippets/data-app/data-app.tsx" snippet="example" %}
```

The `DataApp` component requires SDK version 66 or later.

## Open the data app on a specific page

To open the data app on one of its pages, add the path of the page after the data app's slug:

```html
<metabase-data-app path="store-explorer/orders"></metabase-data-app>
```

The slug is the last part of the data app's address. In `/apps/store-explorer`, the slug is `store-explorer`. You can also add query parameters, such as `store-explorer/orders?active=true`.

To send people to another page of the data app, change `path`. The data app opens the page without reloading. If you change the slug, the embed loads the other data app.

The `<metabase-data-app>` web component doesn't tell your product when people go to another page inside the data app. To send people back to a page, call `setAttribute("path", ...)` again, even with the current value of `path`. To follow page changes, use the React SDK.

### Choose only the first page (React SDK)

To choose the page the data app opens on, and leave navigation to the data app, pass `initialPath` instead of `path`:

```tsx
{% include_file "{{ dirname }}/sdk/snippets/data-app/data-app.tsx" snippet="initial-path" %}
```

`DataApp` ignores later changes to `initialPath`. To show another data app, change the component's `key`.

Pass either `initialPath` or `path`, not both. If you pass both, `DataApp` ignores `initialPath` and logs a warning in the browser console.

### Keep your product in sync with the data app's page (React SDK)

When people click a link inside the data app, the data app goes to another page, but your `path` prop keeps its old value. For example, if `path` is `store-explorer/orders`, and someone clicks through to `store-explorer/orders/42`, setting `path` to `store-explorer/orders` to send them back does nothing, because the prop didn't change.

To keep `path` in sync with the data app, pass `onPathChange`, and give each path it reports back to `path`:

```tsx
{% include_file "{{ dirname }}/sdk/snippets/data-app/data-app-path-sync.tsx" %}
```

The data app calls `onPathChange` with the new path whenever its page changes, for example when someone clicks a [`DataAppLink`](./sdk/api/DataAppLink.html) in the app. The path has the same format as `path`, such as `store-explorer/orders/42?tab=items`. The data app doesn't call `onPathChange` when you change `path` yourself.

To put the data app's page in your product's URL, store the path in your router instead of in state. Pass each path back unchanged.

## Set the height of the data app

### Web component height

To set the height of your data app, set the `height` CSS property on the component:

```html
<metabase-data-app
  path="store-explorer"
  style="display: block; height: 100vh"
></metabase-data-app>
```

The data app inside the web component is at least 600 pixels tall, even when you set a smaller height on the component.

### React SDK height

To set the height of your data app, set the `height` prop:

```tsx
{% include_file "{{ dirname }}/sdk/snippets/data-app/data-app.tsx" snippet="size" %}
```

## Try an embedded data app on your computer with an API key

To embed a data app while you develop your product on your computer, you can [authenticate with an API key](./authentication.md#authenticating-locally-with-api-keys) instead of SSO. An API key works only when the page that embeds the data app runs on `localhost`, `127.0.0.1`, or `[::1]`. On any other address, the embed doesn't load the data app. See [Troubleshooting](#troubleshooting).

1. [Create an API key](../authentication/api-keys.md#create-an-api-key) assigned to a group that can open the data app. See [Give people access to a data app](#give-people-access-to-a-data-app).
2. Add the key to your embed.

   For a web component, add `apiKey` to your config:

   ```html
   <script>
     defineMetabaseConfig({
       instanceUrl: "https://your-metabase.example.com",
       apiKey: "YOUR_API_KEY",
     });
   </script>
   ```

   For the React SDK, add `apiKey` to your auth config:

   ```tsx
   {% include_file "{{ dirname }}/sdk/snippets/data-app/data-app.tsx" snippet="api-key" %}
   ```

The data app shows what the API key's group can see. Before you deploy to production, replace the key with SSO.

## Give people access to a data app

To give people access, add their groups to the data app. See [Choose who can open an app](../data-apps/manage.md#choose-who-can-open-an-app).

Git integration doesn't copy group access between Metabases. After your production Metabase pulls the data app from the repository, add the groups there as well.

When people sign in with SSO, Metabase assigns them to groups based on their SSO token. To give people access, include a group that you added to the data app in each person's token. See [Authentication](./authentication.md).

### If you use row and column security, the data app can't change data

The data app applies [row and column security](../permissions/row-and-column-security.md) like your embedded dashboards do, so each person sees only their own rows and columns. But if row and column security applies to a person on any table in a database, that person can't run the data app's actions on that database: the data app can show that database's data, but not change it. See [What a data app can read and write](../data-apps/build.md#what-a-data-app-can-read-and-write).

### Give tenants access to a data app

If you've turned on [tenants](./tenants.md), the **Add groups** list also includes your tenant groups. In the **Type** column on the **Permissions** tab, tenant groups have a globe icon, and internal groups have a people icon.

![Permissions tab of a data app, with a tenant group and internal groups](https://cdn.metabase.com/docs/726f5177d9e19c6ae87d6f45dd8822d84bab974582fe9816522052ad9bdd5744/data-app-permissions.png)

Tenant users can open a data app only through a tenant group. Internal users can open a data app only through an internal group.

A tenant group needs data access like any other group. After you add a tenant group, check the **Data access** column. If it says **Missing N tables**, see [Check that groups can see the app's data](../data-apps/manage.md#check-that-groups-can-see-the-apps-data).

## Troubleshooting

| Error message                                                                            | Cause                                                                                                                                                                                           | Fix                                                                                                    |
| ---------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------ |
| `You don't have access to this data app.`                                                | The person isn't in a group that can open the data app.                                                                                                                                         | [Add the person's group to the data app](#give-people-access-to-a-data-app).                           |
| `Data app "your-app-slug" was not found or is disabled. Check the app slug in the path.` | No data app with that slug exists on your Metabase.                                                                                                                                             | Check the slug, and check that your production Metabase has pulled the data app.                       |
| `Sorry, you don't have permission to run this query.`                                    | The person's group can open the data app, but can't view its tables.                                                                                                                            | [Give the group access to the tables](../data-apps/manage.md#check-that-groups-can-see-the-apps-data). |
| `Using an API key in production is not allowed.`                                         | A web component uses an API key, but the page that embeds it doesn't run on `localhost`.                                                                                                        | [Set up SSO](./authentication.md), and remove `apiKey` from your config.                               |
| `This embed is using API keys.`                                                          | The React SDK uses an API key, but the page that embeds it doesn't run on `localhost`. The embed is blank. To see the message, click the **Metabase SDK** badge, or check your browser console. | [Set up SSO](./authentication.md), and remove `apiKey` from your auth config.                          |

## Further reading

- [Getting started with data apps](../data-apps/getting-started.md)
- [Build a data app](../data-apps/build.md)
- [Manage data apps](../data-apps/manage.md)
- [Modular embedding components](./components.md)
- [Authentication](./authentication.md)
- [Tenants](./tenants.md)
