---
title: Dashboard filters
summary: Add filter and parameter widgets so people can change what data a dashboard shows, and how the dashboard shows it.
redirect_from:
  - /docs/latest/users-guide/08-dashboard-filters
---

# Dashboard filters and parameters

![Dashboard Filters](https://cdn.metabase.com/docs/8c2d6afe5c94753a9d306a71246adc8b12ee25947aaa51bbb30f93f627fc2656/filters.png?w=2184&h=746)

Instead of creating duplicate dashboards to show different cuts of the same data (like a different dashboard for each quarter), you can add filter or parameter widgets to let people change _what_ data is displayed (filter the data), or _how_ it's displayed (parameterize the data).

## Filter and parameter widgets

There are two basic types of widgets you can add: filters or parameters. The type of filter or parameter widget you choose determines how the widget works, including which fields you can connect to the widget.

### Filter widgets

**Filters** determine _what_ data to show. For example, a date filter might show only data from the last 30 days, or a category filter might show only specific product categories.

- [Date picker](#date-picker-filters)
- [Location](#location-filters)
- [ID](#id-filter)
- [Number](#number-filter)
- [Text or category](#text-or-category-filter)
- [Boolean](#boolean-filter)

### Parameter widgets

**Parameters** determine _how_ to show the data. The time grouping parameter, for example, changes the granularity of time-based visualizations (like showing data by month instead of by day) without removing any data points.

- [Time grouping](#time-grouping-parameter)

## Add widgets to the whole dashboard, a heading, or a single card

You can add widgets to the whole dashboard, to [heading cards](./introduction.md#adding-headings-or-descriptions-with-text-cards), or to individual question cards.

![Filter location](https://cdn.metabase.com/docs/ea16650a2587daa6e220b18cbe895da1b80edc49cb4f2a87268b6b31764a2a5e/filter-location.png?w=2274&h=978)

- **Dashboard-level widgets** can connect to cards on the entire dashboard, across all tabs.
- **Header-level widgets** sit on a heading card and can only be connected to cards on the same tab.
- **Card-level widgets** sit on a question card and can only be connected to that card. Use card-level widgets when you want a filter that only affects a single chart.

By default, prefer dashboard-level widgets.

If, however, your dashboard grows larger, and it doesn't make sense to break the dashboard up into multiple dashboards, you can add widgets to headings and cards so people can filter in place as they scroll through sections. In these cases, you should scope the effects of a heading widget to the section immediately below.

If you want tab-specific widgets, you could either:

- Use a dashboard widget, but only connect the widget to cards on a specific tab. The dashboard widgets will only be visible when people select the tab.
- Use a header widget.

These are just rules of thumb to keep the user experience predictable. Do whatever works for your use case.

## Add a filter or parameter to a dashboard

![Add a Filter](https://cdn.metabase.com/docs/da373c10e31105d931a302fa53f880cc6dd6589514c3cd1fb17bd0d8c175aee5/add-filter.png?w=2160&h=816)

1. While viewing a dashboard, click the **pencil icon** to enter dashboard editing mode.
2. You can add a filter or parameter widget to:

   - **The whole dashboard** (dashboard-level widgets). Click the **filter icon** in the dashboard header. You'll need to connect these dashboard-level filters to individual cards. Metabase will only display dashboard-level widgets if they're connected to a card on the current tab.
   - **A heading card** (header-level widgets). Not text cards, only [heading cards](./introduction.md#adding-headings-or-descriptions-with-text-cards). Hover over the heading card and click the **filter icon**. Header-level widgets can only be connected to cards on the same tab as the heading.
   - **A question card** (card-level widgets). Hover over the card and click the **filter icon**. Card-level widgets can only be connected to the card they're on.

3. Select a [filter type](#filter-and-parameter-widgets).
4. [Connect your filter or parameter widget to one or more dashboard cards](#connecting-a-filter-or-parameter-widget-to-dashboard-cards). Only dashboard-level widgets can be connected to cards on multiple tabs.
5. [Configure your filter](#configure-dashboard-filters-and-parameters).
6. **Save** your changes.

If the filter isn't connected to any of the cards on the current tab, Metabase won't display the filter.

## Filter types

### Date picker filters

When picking a Date picker filter, Metabase will prompt you to pick an operator:

- Month and Year
- Quarter and Year
- Single Date
- Date Range
- Relative Date
- All Options

Single Date and Date Range will provide a calendar widget, while the other options provide slightly different dropdown interfaces for picking values. To get a widget that's just like the date picker in the query builder, choose "All Options".

#### Issues with connecting to a date variable

If you get a message like "A date variable in this card can only be connected to a time type with the Single date option," it's probably because you're connecting your filter to a [basic variable](../questions/native-editor/basic-sql-parameters.md) (and not a field filter) in a native query. You can handle this scenario in a couple of ways:

- **If you want a date picker where people can select multiple dates**, you'll need to change the variable in your SQL code to a [field filter](../questions/native-editor/field-filters.md).
- **If you want the filter widget to just take a single date**, you'll need to change the dashboard filter widget's type to "Single date".

### Location filters

There are four types of Location filters to choose from.

- City
- State
- ZIP or Postal Code
- Country

Additionally, you can select an operator for the location filter:

- **Is**. Select one or more values from a list or search box. Use **Is** when you just want to plug a value into a variable. For multiple values, the card must be either a question built using the query builder, a native/SQL question using a [field filter](../questions/native-editor/field-filters.md), or a basic variable set to accept [multiple values](../questions/native-editor/basic-sql-parameters.md#basic-variable-that-allows-people-to-select-multiple-values).
- **Is not**. Exclude one or more specific values.
- **Contains**. Match values that contain the entered text.
- **Does not contain**. Filter out values that contain the entered text.
- **Starts with**. Match values that begin with the entered text.
- **Ends with**. Match values that end with the entered text.

### ID filter

The ID filter lets people filter on the ID of a user, order, and so on.

You can select how people should filter on this column:

- Dropdown list
- Search box
- Input box

See [Set filter input type](#set-filter-input-type). To control which values appear in the dropdown or search box, see [Change a filter's selectable values](#change-a-filters-selectable-values).

You can give people the option to pick one value or multiple values.

### Number filter

You can choose from:

- Equal to
- Not equal to
- Between
- Greater than or equal to
- Less than or equal to

### Text or category filter

A flexible filter type that lets you create either a dropdown menu or an input box to filter on any text or category field in your cards. Options include:

- **Is**. Select one or more values from a list or search box. Use **Is** when you just want to plug a value into a variable. For multiple values, the card must be a question built using the query builder, a native/SQL question using a [field filter](../questions/native-editor/field-filters.md), or a basic variable set to [multiple values](../questions/native-editor/basic-sql-parameters.md#basic-variable-that-allows-people-to-select-multiple-values).
- **Is not**. Exclude one or more specific values.
- **Contains**. Match values that contain the entered text.
- **Does not contain**. Filter out values that contain the entered text.
- **Starts with**. Match values that begin with the entered text.
- **Ends with**. Match values that end with the entered text.

You can also select how people should filter on this column:

- Dropdown list
- Search box
- Input box

### Boolean filter

A boolean filter allows people to filter data based on true/false values.

## Time grouping parameter

![Time grouping](https://cdn.metabase.com/docs/3c0673415db8448cfd0880713ad0944c806e9d043a0642c54161c8b74b146957/time-grouping.png?w=2240&h=822)

You can add a time grouping widget to a dashboard to change how charts are grouped by time. This widget won't filter the data; it'll change how Metabase aggregates the data. For example, you may want to look at the time series charts grouped by month by default, but give people the option to view the same results by other groupings: by week, by quarter, and so on.

This widget doesn't filter data in the charts; the widget just changes the time granularity for any cards that have a datetime field connected to the widget.

Grouping options include:

- Minute (or minute of hour)
- Hour (or hour of day)
- Day (or day of week, month, or year)
- Week (or week of year)
- Month (or month of year)
- Quarter (or quarter of year)
- Year

To connect a time grouping widget to a SQL question, you'll need to insert time grouping parameters in your code. See [time grouping parameters](../questions/native-editor/time-grouping-parameters.md).

## Connecting a filter or parameter widget to dashboard cards

For each widget that you add, you'll need to tell Metabase which column the filter should update for each card.

Click a card's dropdown menu to select the field that you want the widget to filter on.

Here we've wired up a text filter to the "Event types" card, telling Metabase that the column to filter on should be the `Analytics.Event.Button.Label` field:

![Wiring up a dashboard filter to a card](https://cdn.metabase.com/docs/01ea6bd9c089146e29305bf1bcc8f6f9583f89cbd39af399cd57c69dd8fba9e0/wiring-cards.png?w=2284&h=1308)

Which cards you can connect a filter or parameter widget to depends on:

- Whether the card has a relevant field (i.e., the field the widget is filtering).
- Where the widget is located: on the dashboard, heading card, or question card. Only dashboard widgets can be connected to cards across all [dashboard tabs](./introduction.md#dashboard-tabs). Widgets on heading and question cards are restricted to the cards on their respective tabs.

For cards built in the query builder, _filters_ can be connected to fields at any stage of the query. _Time grouping parameters_ can only be connected to fields in the last stage of the query, and so to make use of time grouping parameters, your query should have a summary by a datetime field as the last stage. For example, if you have a query that's just computing `Count` of products by `Category` and `Created At`, you'll be able to connect the time grouping parameter to the `Created At` grouping, but if you modify the query to filter for results with `Count > 100`, you won't be able to connect time grouping parameter on a dashboard to that query because the last stage is now a filter.

### Auto-connecting filters to cards

If there are other cards that also have the field you select, Metabase will offer to automatically connect the filter to those cards too (including relevant cards on other tabs). If you later add a card with the selected field, Metabase will also try to connect that filter to the new card.

To undo this auto-connecting of cards, click the notification that pops up when Metabase auto-connects the cards, or manually disconnect the cards by clicking the "X" next to the connected field.

## Wiring up dashboard filters to text cards

You can even wire up filters to text cards, but only if [the text card includes a variable](./introduction.md#including-variables-in-text-cards).

## Filtering dashboards with native/SQL questions

To connect a dashboard filter widget to a card with a question created with the native editor, you'll need to [add a field filter or basic variable to your query](../questions/native-editor/sql-parameters.md).

If your native query uses a basic variable (and not a field filter), you'll only be able to use dashboard filter types that select a single value (so for example, you won't be able to use date range filters).

For parameters, check out [Time grouping parameters in SQL](../questions/native-editor/time-grouping-parameters.md).

## Configure dashboard filters and parameters

To edit settings for a dashboard filter or parameter:

1. Click the **pencil** icon to enter dashboard editing mode.
2. Click the widget you want to edit.
3. A widget editing sidebar will open on the right side

   From this editing view, you can wire up dashboard cards to the filter, or use the filter settings sidebar to:

   - [Rename a dashboard widget](#rename-a-dashboard-widget)
   - [Change widget type](#change-filter-or-parameter-type)
   - [Change filter operator](#change-filter-operator)
   - [Set filter input type](#set-filter-input-type)
   - [Make a multi-select filter](#make-a-multi-select-filter)
   - [Change a filter's selectable values](#change-a-filters-selectable-values)
   - [Set a default filter value](#set-a-default-filter-value)
   - [Make a filter required](#make-a-filter-or-parameter-required)
   - [Move a filter](#move-a-filter-or-parameter)
   - [Remove a filter](#remove-a-filter-or-parameter)

### Rename a dashboard widget

1. In dashboard edit mode, click the filter you want to edit.
2. In the filter editing sidebar, change the **Label** text.

Renaming the filter only affects the filter's display; the label has no effect on which columns Metabase filters.

### Change filter or parameter type

You can change the [type](#filter-types) of an existing filter (for example, from a Date filter to a Text filter). Any incompatible columns connected to the widget will be disconnected.

To change the widget type:

1. When viewing a dashboard, click the **pencil** icon to **Edit the dashboard**.
2. Click on the filter or parameter you want to edit. A widget editing sidebar should pop up on the right side.
3. In the sidebar, change the type of filter or parameter. Changing the widget type disconnects the widget from all cards. You'll need to reconnect the widget to the relevant columns on each card for the new type. If you've changed the widget type by mistake and want to restore the widget and its connections to cards, you can exit dashboard edit mode without saving your changes.

### Change filter operator

For some [filter types](#filter-types), you can configure the filter operator - meaning, how Metabase should use the value that a person passed in the filter. For example, for a Number filter, you can configure whether Metabase should filter for values exactly equal to the value passed in the filter, greater than the value, or less than the value.

To change the operator for a dashboard filter:

1. When viewing a dashboard, click the **pencil** icon to **Edit the dashboard**.
2. Click on the filter you want to edit. A widget editing sidebar should pop up on the right side.
3. In **Filter operator**, pick the filter operator. The options will depend on the filter type. Some filter types (for example, ID) don't have operator selection.

### Set filter input type

You can set a widget to display options as a dropdown menu, search box, or input box.

[Metadata settings](../data-modeling/metadata/metadata-editing.md#filtering) for the filtered column, including [variable settings in native queries](../questions/native-editor/filter-widgets.md#dropdown-menu-and-search), can also affect the filter's appearance.

For example, if the column you're connecting a filter to is configured in the [metadata settings](../data-modeling/metadata/metadata-editing.md#filtering) to display a search box instead of a dropdown, that metadata setting will take precedence.

To configure filter input type:

1. In dashboard edit mode, click the filter you want to edit.
2. From the filter settings sidebar, set **How should people filter on this column?**:

   - [Dropdown list](#dropdown-list)
   - [Search box](#search-box)
   - [Input box](#plain-input-box)

#### Dropdown list

A list of all the possible values in a column. People can use checkboxes to select more than one value on [multi-select filters](#make-a-multi-select-filter). If you want the list of filter values to load instantly (from cache), you should choose the dropdown widget.

If you're not seeing the **Dropdown list** option and your dashboard filter is based on a column from a:

- Table or model built with the query builder: an admin will need to [enable the dropdown widget](../data-modeling/metadata/metadata-editing.md#changing-a-search-box-filter-to-a-dropdown-filter) for that column from Metabase's **Admin settings**.
- Model built with a SQL query: go to your [model's metadata settings](../data-modeling/models/models.md#add-metadata-to-columns-in-a-model), find your column, and set the **Database column this maps to**.

#### Search box

A search box that suggests a list of matching filter values as you type. The suggestion list will display checkboxes for [multi-select filters](#make-a-multi-select-filter).

The search box is a good choice for most columns containing labels, categories, statuses, and so on. It's the default filter widget for columns with fewer than 100 unique values.

#### Plain input box

An input box that lets people enter plain text (no suggestion list).

Useful for looking up partial matches (such as the ["contains" filter](#text-or-category-filter)) in columns that contain free text, such as comments or descriptions. The input box is the default filter widget for columns with more than 100 unique values.

### Make a multi-select filter

1. In dashboard edit mode, click the filter you want to edit.
2. From the sidebar, find **People can pick** and select "Multiple values".

A multi-select filter with the widget type [Dropdown list](#dropdown-list) or [Search box](#search-box) will display a list of values with checkboxes.

### Change a filter's selectable values

1. In dashboard edit mode, click the filter you want to edit.
2. From the sidebar, find **How should users filter on this column?**.
3. Select "Dropdown list". If you don't see "Dropdown list" as an option, go to [Filter widgets: Dropdown list](#dropdown-list) for more info.
4. Click **Edit** (to the right of "Dropdown list") to specify where the values should come from:

   - **From connected fields:** Use the values from the field the filter is connected to.
   - **From another model or question:** Pick a model or question (built with either the query builder or SQL), then set the **Column to supply the values** that the filter should pass along. You can also set a **Column to supply the labels** to show friendly labels in the dropdown while still filtering on the underlying values. For example, you could filter on product ID while showing the product's title so people can search for products by name or ID.
   - **Custom list:** Enter each value on its own line. To show a display label in the dropdown in place of the value, add a comma after the value, then the label. If a value or label contains a comma, wrap it in double quotes. For example:

     ```
     Active
     CA,California
     "Smith, Jane"
     42,"Gadgets, Widgets, and Gizmos"
     "Doe, John","John Doe (Sales)"
     ```

     In this example, the filter passes along `CA` when people pick "California".

![Selectable values](https://cdn.metabase.com/docs/d781e8a3f9f5bed90bfd380a139a0e2fb161f144c9847a21c9037698065fa77d/selectable-values.png?w=2380&h=1512)

### Set a default filter value

You might want to set a default filter value, like "Active," so that when people load your dashboard, they only see data for "Active" records (not "Inactive," "Canceled," and so on).

1. When viewing a dashboard, click the **pencil** icon to **Edit the dashboard**.
2. Click on the filter you want to make required. A filter sidebar should pop up on the right side.
3. In the sidebar, scroll down and choose a value from the **Default value** input field.

### Make a filter or parameter required

You can tell Metabase to require a filter so that people _must_ filter the dashboard by a certain column on a card. If you require a filter, you'll also need to supply a default value for that filter.

You might want to require a filter value if:

- Your unfiltered dashboard contains questions that pull lots of data. Enforcing filtered data can prevent people from inadvertently querying tons of data and running up your data warehouse costs.
- The questions on your dashboard don't make sense without a filter. For example, if you create a dashboard intended to view data relevant to a specific customer (as opposed to all customers), you can require a customer ID so that the dashboard only loads data for a particular customer.

To require a value for a dashboard filter:

1. When viewing a dashboard, click the **pencil** icon to **Edit the dashboard**.
2. Click on the filter you want to make required. A filter sidebar should pop up on the right side.
3. In the filter settings sidebar, scroll to the toggle **Always require a value**.
4. Specify the default value for the filter.

### Move a filter or parameter

Widgets can be displayed and applied on dashboard, header, or card level, see [Add widgets to the whole dashboard, a heading, or a single card](#add-widgets-to-the-whole-dashboard-a-heading-or-a-single-card). If you want to change the level of the filter - for example, move a dashboard filter into a card filter, or a header filter into a dashboard filter - you'll need to move it in the filter settings (you can't drag filters to a different level).

To move a filter:

1. In dashboard edit mode, click the filter or parameter you want to edit.
2. From the sidebar, click **Move filter**.
3. Select a card or header to move the widget to. Select "Top of the page" to make the widget into a dashboard-wide filter or parameter.
4. Make sure that the widget is connected to the right columns.

### Remove a filter or parameter

1. In dashboard edit mode, click the filter you want to edit.
2. From the sidebar, click **Remove**.

If you accidentally remove a filter, just click **Cancel** in the top-right to exit dashboard edit mode without saving your changes.

## Reorder filters

To reorder dashboard-wide filters:

1. While viewing a dashboard, click the **pencil** icon to enter edit mode.
2. In dashboard edit mode, click the grabber handle (six dots) on the right side of a filter widget, then drag the widget to a different position.

   You can't drag a dashboard level filter to a header or a card. To move a dashboard-level filter to a header or a card, see [Move filter](#move-a-filter-or-parameter).

## Linking filters

See [Linked filters](linked-filters.md).

## Auto-apply filters

By default, each time you change the value in a filter on a dashboard, the dashboard will refresh to get the results of each card with that new filter value applied.

If a dashboard is particularly large or slow, or you have multiple filters that you want to adjust before the dashboard refreshes its results, you may want to tell Metabase when to apply those filters and refresh the dashboard.

To turn off the automatic application of filters:

1. View the dashboard (not in edit mode) and click the three-dot menu **...**.
2. Select **Edit settings**.
3. In the **General** section, toggle off **Auto-apply filters**.

With auto-apply turned off, each time you change a value in a filter, you'll need to click the **Apply** button to refresh the dashboard with the new filter value.

![Click Apply to apply the filters and refresh the dashboard](https://cdn.metabase.com/docs/2bc80d849318d4cfbeea4f1820f153678cfe8e6fd8f424a4bc014dec95bb2241/apply-button.png?w=2246&h=1516)

## Using filter widgets

Once you've added a filter to your dashboard, click the filter widget to select a value and activate the filter. To stop filtering, click the blue X.

Your active filter will only apply to your view of the dashboard. If someone else is viewing the same dashboard link at the same time, they won't see your filter.

![Using a filter](https://cdn.metabase.com/docs/c1e8030d4aeabfe5378acbdecb80c4247a644d2a79194f4fc93323a9f1c73d99/use-filter.png?w=1168&h=150)

You can also set up a dashboard question to [update a filter on click](./interactive.md#use-a-chart-to-filter-a-dashboard).

### Collapse filters to one row

If a dashboard's filters don't fit on one row, a **chevron** icon appears next to them. To hide the filters that don't fit, click the **chevron** icon (its tooltip says **Show fewer filters**). Filters that have a value get space on the row before filters that don't. If a filter with a value still doesn't fit, Metabase hides that filter too.

To see the hidden filters again, click the **chevron** icon. The tooltip says how many filters are hidden, like **Show 2 more filters**. If any hidden filters have a value, the tooltip also says how many, like **Show 2 more filters (1 active)**.

![A dashboard with its filters collapsed to one row. The tooltip of the chevron icon says "Show 4 more filters"](./images/collapse-filters.png)

While you're editing a dashboard, Metabase shows all the filters.

You can also collapse filters on [public links](../embedding/public-links.md) and in [embedded dashboards](../embedding/introduction.md).

## Metabase remembers your last filter values

Metabase saves filter values on a dashboard when you change them. The next time you open the dashboard, Metabase applies the filter values you last used instead of the dashboard's [default values](#set-a-default-filter-value). Your filter values don't affect other people's views.

Metabase doesn't apply your last-used values when:

- **You visit the dashboard through a link that includes filter values**, like `?category=Widget`. Metabase applies the values in the link, and uses the default values for any filters that aren't in the link (not your last-used values).
- **You're viewing a [public link](../embedding/public-links.md) or a [guest embed](../embedding/guest-embedding.md)**.

To go back to a filter's default value, click the **Reset filter to default state** icon on the filter widget. To reset every filter on the dashboard, click the three-dot menu **...** and select **Reset all filters**.

Admins of self-hosted Metabases can force dashboards to always show the default values when a dashboard first loads with the [`MB_DASHBOARDS_SAVE_LAST_USED_PARAMETERS`](../configuring-metabase/environment-variables.md#mb_dashboards_save_last_used_parameters) environment variable. 

## Further reading

- [Introduction to dashboards](./introduction.md)
- [Interactive dashboards](./interactive.md)
- [Dashboard subscriptions](./subscriptions.md)
- [Charts with multiple series](./multiple-series.md)
- [Learn dashboards](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/dashboards)
