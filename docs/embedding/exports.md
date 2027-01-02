---
title: Export results from your embeds
summary: "Turn downloads on or off for embedded questions and dashboards, restrict downloads for groups, and customize the download button."
---

# Export results from your embeds

People can download the results of an embedded question or dashboard card as a CSV, XLSX, JSON, or PNG. They can also download an embedded dashboard as a PDF. For details on each format, see [Exporting results](../questions/exporting-results.md).

By default, downloads are enabled on OSS and Starter plans. On Pro and Enterprise plans, you can choose which embeds allow downloads and restrict downloads for groups.

## Turn downloads on or off

{% include plans-blockquote.html feature="Disabling downloads" convert_pro_link_to_embedding=true %}

To show or hide download buttons, add an attribute to the dashboard or question component:

- **Web components:** Set `with-downloads` to `"true"` or `"false"`.
- **React SDK:** Set `withDownloads` to `true` or `false`.

The default depends on your plan:

- **OSS and Starter:** Downloads are on and can't be turned off.
- **Pro and Enterprise:** Downloads are off. Set the attribute to `true` to turn them on.

The embed wizard sets the attribute for you with the **Allow downloads** toggle.

### Web component downloads

```html
<metabase-dashboard dashboard-id="1" with-downloads="true"></metabase-dashboard>
```

### React SDK downloads
 
```tsx
{% include_file "{{ dirname }}/sdk/snippets/exports/downloads.tsx" snippet="example-dashboard" %}
```
 
For every attribute and prop, see the [dashboard reference](./dashboard-reference.md) and the [question reference](./question-reference.md).

## Restrict downloads with permissions

{% include plans-blockquote.html feature="Download permissions" is_plural=true convert_pro_link_to_embedding=true %}

For embeds where people sign in (SSO and the React SDK), Metabase enforces the [**Download results** permission](../permissions/data.md#download-results-permissions) of the person's group. Set the permission in **Admin** > **Permissions** > **Data**. For each group, you can set it to **No**, **10 thousand rows**, or **1 million rows**.

The attribute shows or hides the download button. The permission determines whether a download succeeds and how many rows the download includes. If a person's group doesn't have permission to download, the button still shows but the download fails silently.

Guest embeds don't sign people in, so download permissions don't apply. The `with-downloads` attribute is the only control on a guest embed.

## Customize the download button (React SDK only)

To move the download button in a [custom question layout](./query-builder.md#customize-the-query-builders-layout), use the `InteractiveQuestion.DownloadWidget` or `InteractiveQuestion.DownloadWidgetDropdown` components:

```tsx
{% include_file "{{ dirname }}/sdk/snippets/exports/downloads.tsx" snippet="example-download-widget" %}
```

To remove the download option from dashboard cards, set `withDownloads` to `false` in the `dashboardCardMenu` plugin. See [Customize the menu on dashboard cards](./dashboard.md#customize-the-menu-on-dashboard-cards-react-sdk-only).

## Remove Metabase branding from exports

On OSS and Starter plans, PDF and PNG exports have a "Made with Metabase" logo. On Pro and Enterprise plans, exports don't have Metabase branding. See [Remove Metabase branding from exports](../questions/exporting-results.md#remove-metabase-branding-from-exports).

## Further reading

- [Exporting results](../questions/exporting-results.md)
- [Download results permissions](../permissions/data.md#download-results-permissions)
- [Embed a dashboard](./dashboard.md)
- [Embed a chart](./chart.md)
- [Configure your embeds](./config.md)