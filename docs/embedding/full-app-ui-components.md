---
title: Full app embedding UI components
description: Customize the UI components in your full app Metabase embed by adding parameters to the embedding URL.
redirect_from:
  - /docs/latest/embedding/interactive-ui-components
---

# Full app embedding UI components

{% include plans-blockquote.html feature="Full app embedding" convert_pro_link_to_embedding=true%}

To change the interface of your full app embed, you can add parameters to the end of your embedding URL. If you want to change the colors or fonts in your embed, see [Customizing appearance](../configuring-metabase/appearance.md).

> For more granular control of embedded components, consider using [Modular embedding](./modular-embedding.md) instead of full app embedding - it's an improved, more customizable option for embedding Metabase elements.

For example, you can disable Metabase's [top nav bar](#top_nav) and [side nav menu](#side_nav) like this:

```
your_embedding_url?top_nav=false&side_nav=false
```

![Top nav and side nav disabled](https://cdn.metabase.com/docs/0541c80ac60c53e2d226007111440212e4c524369b8fce050e7beae694d2909c/no-top-no-side.png?w=2586&h=1282)

Here's an example using the URL constructor to add parameters to the URL for the iframe:

```tsx
const mods = "logo=false&top_nav=true&search=true&new_button=true";

app.get("/sso/metabase", restrict, (req, res) => {
  const ssoUrl = new URL("/auth/sso", METABASE_SITE_URL);
  ssoUrl.searchParams.set("jwt", signUserToken(req.session.user));
  ssoUrl.searchParams.set("return_to", `${req.query.return_to ?? "/"}?${mods}`);

  res.redirect(ssoUrl);
});
```

Parameters include:

- [Action buttons](#action_buttons)
- [Additional info](#additional_info)
- [Breadcrumbs](#breadcrumbs)
- [Entity types](#entity_types)
- [Header](#header)
- [Locale](#locale)
- [Logo](#logo)
- [New button](#new_button)
- [Search](#search)
- [Side nav](#side_nav)
- [Top nav](#top_nav)

> To make sure that query parameters are preserved when using [click behavior](../dashboards/interactive.md#customizing-click-behavior), configure the [Site URL](../configuring-metabase/settings.md#site-url) Admin setting to be your Metabase server URL.

## `action_buttons`

Visible by default on question pages when the [header](#header) is enabled.

To hide the action buttons such as **Filter**, **Summarize**, the query builder button, and so on:

```
header=false&action_buttons=false
```

![Action buttons](https://cdn.metabase.com/docs/5d90af782588cd0210e53b1287c77081ca7d9cd37953c38a62d39f1bb537204a/action-buttons.png?w=1242&h=126)

## `additional_info`

Visible by default on question and dashboard pages when the [header](#header) is enabled.

To hide the gray text "Edited X days ago by FirstName LastName", as well as the breadcrumbs with collection, database, and table names:

```
header=false&additional_info=false
```

![Additional info](https://cdn.metabase.com/docs/ed430125f88fbeff7340d6b480a625da806d8197ad1d8a169d5f5195ba7ea0b5/additional-info.png?w=1406&h=290)

## `breadcrumbs`

Shown by default in the top nav bar. Collection breadcrumbs show the path to the item (i.e., the collection(s) the item is in). This does not affect Data breadcrumbs if the user has Query Builder permissions. To hide the breadcrumbs:

```
breadcrumbs=false
```

## `data_picker`

`data_picker` controls the menu for selecting data sources in questions.

![Simple data picker](https://cdn.metabase.com/docs/e5f8d9c361b56b19d7565802227a2d833d8d4e9784b4649a3968de97141504bf/data-picker.png?w=2384&h=822)

The default behavior for the data picker is:

- Show tables, models, metrics, and the Library.
- Exclude questions.
- Display a simple dropdown menu. If people have access to 100 or more tables, models, and metrics, Metabase shows the full data picker instead.

You can opt for the full data picker by setting `data_picker=staged`:

![Full data picker](https://cdn.metabase.com/docs/1dc943a580d7ec12645cdaa853afa54bc17d8611c5005f2c9f13e397f2cb488c/full-data-picker.png?w=2392&h=814)

The above data picker has three entity types selected:

```
data_picker=staged&entity_types=table,model,question
```

## `entity_types`

You can show or hide different entity types in the data picker, sidebar, and the New button menu. For example, you may only want to show tables:

```
entity_types=table
```

If only tables are allowed, the sidebar won't show models:

![Sidebar without models](https://cdn.metabase.com/docs/bdcaf23a1ddc4d630df599f58ad1d6d36e8456777726dbb33137711a18430777/sidebar-without-models.png?w=2540&h=624)

Available entity types are:

- `table`
- `model`
- `question` (only works with `data_picker=staged`)

Setting `entity_types` always leaves metrics and the Library out, because `metric` and `semantic-layer` aren't `entity_types` values. To keep them in the picker, don't set `entity_types`.

You can separate entity types with a comma:

```
entity_types=table,model
```

## `header`

Visible by default on question and dashboard pages.

To hide a question or dashboard's title, [additional info](#additional_info), and [action buttons](#action_buttons):

```
header=false
```

## `locale`

You can change the language of the user interface via a parameter. For example, to set the locale to Spanish:

```
locale=es
```

Read more about [localization](../configuring-metabase/localization.md).

## `logo`

Whether to show the logo that opens and closes the sidebar nav. Default is true. The logo's behavior depends on the `side_nav` setting:

| `logo` | `side_nav` | Result                                                                |
| ------ | ---------- | --------------------------------------------------------------------- |
| true   | true       | Shows your configured logo in the sidebar                             |
| true   | false      | No sidebar or logo functionality                                      |
| false  | true       | Shows a generic sidebar icon (gray when normal, brand color on hover) |
| false  | false      | No sidebar or logo, with breadcrumbs aligned to the left edge         |

## `new_button`

Hidden by default. To show the **+ New** button used to create queries or dashboards:

```
top_nav=true&new_button=true
```

## `search`

Hidden by default. To show the search box in the top nav:

```
top_nav=true&search=true
```

## `side_nav`

The navigation sidebar is shown on `/collection` and home page routes, and hidden everywhere else by default.

To allow people to minimize the sidebar:

```
top_nav=true&side_nav=true
```

![Side nav](https://cdn.metabase.com/docs/4ea17444b66a72d7860e9adbc5177bb5dcd9277f207ab5c034f1fd406c2a4773/side-nav.png?w=2530&h=776)

## `top_nav`

Shown by default. To hide the top navigation bar:

```
top_nav=false
```

![Top nav bar](https://cdn.metabase.com/docs/1c57b1268622e2ca6547095dcdc9ba6cf11e762def24d4ccc5320fe9f80f770e/top-nav.png?w=2528&h=102)

The `top_nav` parameter controls the visibility of the entire top navigation bar. When `top_nav` is set to `false`, all child elements (`search`, `new_button`, and `breadcrumbs`) are automatically hidden. When `top_nav` is set to `true`, you can individually control the visibility of these child elements.
