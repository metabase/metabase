---
title: Tables
summary: Arrange, hide, resize, freeze, and format columns, add conditional formatting, and filter or summarize right from a column heading.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/table
---

# Tables

![A table in Metabase](https://cdn.metabase.com/docs/dadb1a05ad0a1153a58c710fc1af911b92e76f01ea556b3f85f2b4f9ad24bc19/table.png)

Tables are data's natural habitat.

## Rearranging, adding, and hiding columns

Open up the settings for your table visualization and you'll see the Columns tab, which displays all the columns currently being shown in the table. To hide a column, click the eye icon.

To manage these columns, including columns from linked tables, just click **add or remove columns**. Check the boxes next to the columns you want to show in the **visible section**, or uncheck to hide them.

When viewing tables, you can click on the **gear** icon in the bottom left to bring up the columns picker. Click **Add or remove columns** to search for and pick columns, including columns from related tables.

![Adding or removing columns](https://cdn.metabase.com/docs/7c90f9acd0dd958531df01f48f4a4602c7f5b4e35ed0b31c5dffa663c9fb5d46/column-selection.png)

Admins (and people in groups with access to table metadata) can hide columns across your entire Metabase by marking them as hidden in the [table metadata settings](../../data-modeling/metadata/metadata-editing.md#field-visibility).

> **Hiding columns should _not_ be used to secure sensitive information**. Hiding columns in table visualization settings only affects the visibility of the columns _in the visualization_, not in the query results. Even people with view-only permissions to the question will be able to change the visualization settings and unhide columns. To exclude a column from the results of a specific query, uncheck the column in the "Data" block of the query builder.

To rearrange the order of the columns, simply click and drag any of the columns in the sidebar. You can also click on a column's heading in the table and drag the column to another position in the table.

## Custom columns

To add a column to a question built with the query builder:

1. Click the **+** button in the upper right of the table.

   A formula bar opens above the results.

2. Write a [custom expression](../query-builder/expressions.md), like `[Subtotal] - [Discount]`.
3. Press Enter, or click the **checkmark** icon. To cancel, press Esc.

   Metabase adds the column to the end of the table.

![Adding a custom column in the formula bar](https://cdn.metabase.com/docs/0e614b82c44c246abb72af7fd2f56a1641ee0ae810a4b84f12433fdc2fb5efbf/add-column.png)

To change a custom column's formula, click the column's heading and pick **Edit formula**.

To extract part of a column, like the month of a date, or to combine text columns, click the column's heading. See [Column heading options](#column-heading-options-for-filtering-and-summarizing).

You can also [add custom columns in the editor](../query-builder/editor.md#custom-columns).

## Add row numbers to a table

To number the rows of a table, click on the **gear** icon in bottom left to bring up the table formatting sidebar. In the **Columns** tab, toggle on **Show row index**. Metabase will add a column to the left of the table displaying a number for each row.

![Add row numbers to a table](https://cdn.metabase.com/docs/50505829b9a27771ceaa57b31dad2ed95e92537c07e8c9714db96eea037835f2/show-row-index.png)

## Resize columns

To change the width of a column, you can click and drag the edges of the column's header.

## Stripe rows

To make wide tables easier to read, you can shade every other row.

1. Click the **gear** icon in the bottom left to open visualization settings.
2. Switch to the **Display** tab.
3. Toggle on **Striped rows**.

Striped rows also apply when the table is sent in a [dashboard subscription or alert](../../dashboards/subscriptions.md). Any [conditional formatting](#conditional-table-formatting) colors take precedence over the striped row effect.

## Freeze columns or rows

You can freeze a number of columns and/or rows, so that they'd stay on the screen while you scroll. Sticky columns are especially useful when viewing wide tables, as you can keep the column that identifies the row (like `account_name`) on the screen as you scroll across the columns.

To freeze rows or columns when viewing a table:

1. Click the **gear** icon in the bottom left to open visualization settings.
2. Switch to the **Display** tab.
3. Toggle on **Freeze rows** and/or **Freeze columns**.
4. Enter the number of columns or rows you want to freeze. You can [rearrange columns](#rearranging-adding-and-hiding-columns) to make sure the columns you want to freeze appear first.

![Freeze columns](https://cdn.metabase.com/docs/ba5123a2921af39e05ba87583b63b93f454df8660f1e15c59abe4380e2f046a2/freeze-columns.png)

## Column heading options for filtering and summarizing

![Column actions](https://cdn.metabase.com/docs/c38ab18dd21144000587df93fb8b29cbb815a940b3a13b5016a9b11b16c5ff4f/column-actions.png)

Click on a column heading and Metabase will present quick options for filtering and summarizing the data. The options for the column depend on the column's data type (ID, Text, Number, Date).

### Filter by this column

You can enter a value and filter the column value:

Text filters:

- Is / Is not
- Contains / Does not contain
- Starts with / Ends with
- Is empty / Not empty

Number filters:

- Between
- Greater than / Less than
- Greater than or equal to / Less than or equal to
- Equal to / Not equal to
- Is empty / Not empty

### Distribution

Clicking on Distribution will summarize the data by counting the rows and grouping the counts by the values in the column.

### Distinct values

Get a count of unique values.

### Combine columns

You can combine one or more text columns. For example, a first name column with a last name column.

You can tell Metabase how to combine the columns by specifying a separator, like a space, or comma, or the word "Danger".

Custom columns show **Edit formula** instead, so you can change the formula behind the column.

### Extract day, month...

From a datetime, you can grab:

- **Hour of day**: 0, 1, 2...
- **Day of month**: 0, 1, 2...
- **Day of week**: Monday, Tuesday...
- **Month of year**: Jan, Feb...
- **Quarter of year**: Q1, Q2...
- **Year**: 2024, 2025...

### Extract domain, subdomain, host, or path

Grab the domain or host from a URL or email. So if you have `https://www.example.com/path/to/page#heading-on-page`:

- Host: `example.com`
- Domain: `example`
- Subdomain: `www`
- Path: `/path/to/page`

> Extracting parts of a URL or email is unavailable for MongoDB, SQLite, and SQL Server. For Druid, extracting domain and host is only available for the Druid-JDBC driver.

### Sum over time

Add up all the values and group by a time period, generally by month.

## Table cell click options

![Clicking on a table cell gives you different options depending on the column's data type](https://cdn.metabase.com/docs/8eff58dc711563a4f0c986dafbae3ec10a321183dd859f56a15104830e18ce0f/cell-action-string.png)

Clicking on a table cell will give you different options based on the data type and its values.

## Copy cells from a table

To copy results from a table, select the cells you want, then press **Cmd/Ctrl + C**. Metabase copies the values with their column headings, separated by tabs, so you can paste them into a spreadsheet.

To select cells:

- To select a single cell, click the cell.
- To select a range of cells, click and drag.
- To select all the cells between the selected cell and another cell, Shift + click the other cell.
- To add a cell to (or remove it from) your selection, Cmd/Ctrl + click the cell.

You can use the arrow keys to move the selection, and press **Esc** to clear it.

Metabase copies the values as they're formatted in the table. To copy the raw, unformatted values instead, press **Cmd/Ctrl + Shift + C**.

## Detail views

![Detail view](https://cdn.metabase.com/docs/42823c9c402a5bb53591381fe4fbb7227b66497eabfb7477839d4b0e873f4673/detail-view.png)

To make records easier to read, you can click on an entity key column (either a primary or foreign key) to bring up a detail view. For example, clicking on an order `ID` will bring up details from that order.

## Column formatting options

To format the display of any column in a table, click on the column heading and choose the **Formatting** option. You can also get there by clicking the three-dot menu (**...**) next to any column in the **Columns** tab of the visualization settings.

![Column formatting](https://cdn.metabase.com/docs/155c42179c40affeaf6459a976262279228a88fc789c39561481eb9c3bdef5f6/column-header-formatting.png)

The options you see will differ depending on the type of column you're viewing. For number, currency, duration, and date options, see [Formatting values on a chart](./visualization-settings/formatting.md). Tables also have the following options.

### Column title

You can rename the column.

### Alignment

You can display the values on the left, right, or in the middle (i.e., centered) of the column.

### Show a mini bar chart

For number columns, this option displays a small horizontal bar next to each number in this column to show its size relative to the other values in the column.

### Wrap text

For text columns, you can toggle text wrapping, which is useful for columns with long text values like comments.

### Display as text, link, or image

You can display a column as:

- Text
- [Link](#display-text-as-a-link)
- Email link
- [Image](#display-url-as-an-image)
- Choose automatically (Metabase guesses based on the values).

The options depend on the column's [semantic type](../../data-modeling/metadata/semantic-types.md).

#### Display text as a link

If you select link, you can also change the text displayed, and use parameters for both the link text and the link's URL.

For example, you could create a dynamic URL using a parameter from another column in the results:

```html
{% raw %} https://www.example.com/{{category}} {% endraw %}
```

In the above example, Metabase would take the value for the `category` column for that row (in this case `widget`), and insert it into the URL:

```html
https://www.example.com/widget
```

#### Display URL as an image

If you select image, and the text is a link to an image asset, Metabase will display the image in the table cell.

## Conditional table formatting

Sometimes it's helpful to highlight certain rows or columns in your tables when they meet a specific condition. You can set up conditional formatting rules by going to the visualization settings while looking at any table, then clicking on the **Conditional Formatting** tab.

![Conditional formatting](https://cdn.metabase.com/docs/e7e45487b99045a0c3199c632d9bd0427c83d9716c15de4f9a4524654e249a60/conditional-formatting.png)

When you add a new rule, you'll first need to pick which column(s) should be affected. Your columns can be formatted in one of two ways:

- **Single color**. Pick single color if you want to highlight cells in the column if they're greater, less than, or equal to a specific number, or if they match or contain a certain word or phrase. You can optionally highlight the whole row of a cell that matches the condition you pick so that it's easier to spot as you scroll down your table.
- **Color range**. Choose color range if you want to tint all the cells in the column from smallest to largest or vice versa. This option is only available for numeric columns.

You can set as many rules on a table as you want, and change the order in which those rules are applied. If two or more rules disagree with each other, the rule that's on the top of your list of rules will win. You can click and drag your rules to reorder them, and click on a rule to edit it.

## Adding tables to dashboards

When you add a table to a dashboard, you can add [custom destinations](../../dashboards/interactive.md#custom-destinations) to individual columns, wire up filter widgets, and more. To see an example of a table used in a dashboard, check out our article on [building a record lookup tool with Metabase](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/dashboards/build-a-record-lookup-tool).

## Table pagination on dashboard cards

When you add a table to a dashboard, the table will be scrollable by default. You can paginate the rows by:

1. Clicking on the **Pencil** icon to edit the dashboard.
2. Hovering over the dashcard containing the table, and clicking the **Visualization** icon.
3. In the **Columns** tab, toggle on **Paginate results**.

![Paginate table results on dashboard card](https://cdn.metabase.com/docs/32ca880377d97f34a1c952c93141a6685a823f177c5508696003970f0f256ffe/paginate-table-on-dashboard-card.png)

## Foreign key remapping

Here's one last cool feature, though it requires an admin to change some settings in the Data Model section. Foreign keys are useful, but they're generally not meaningful for (human) readers. Instead of displaying a foreign key as a number, say a product ID, it'd be nice to display the values as the product's `Title`. Metabase can substitute foreign keys with values from the foreign table that are associated with that entity key. What this means is that instead of showing the `Product_ID` value, you can set it up so that people will instead see the product `Title`, like "Lightweight Wool Computer." Your Metabase admins can set this up in the **Admin Panel** in the **Data Model tab**. In this case, we'll select the `Orders` table, and change the foreign key from the `Products` table to instead display in the Order table as the `Product → Title`.

### Pivoted tables

> This auto-pivoting is distinct from the [pivot table](./pivot-table.md) visualization.

If your table is a result that contains one numeric column and two grouping columns, Metabase can "pivot" your table, like in the example below, where row values for the `Category` column (`Doohickey`, `Gadget`, `Gizmo` and `Widget`) become column headings. If you open up the visualization settings by clicking the gear icon, you can choose which column to pivot in case Metabase got it wrong. You can also turn off the pivoting behavior entirely.

![Pivot table](https://cdn.metabase.com/docs/0ee649962758da53db67379f7f3faaab4c964f953f7c422436c1a49b25619d11/pivot.png)

## Table export options

See [Exporting results](../exporting-results.md).

## Further reading

- [Pivot tables](./pivot-table.md)
- [Detail](./detail.md)
- [Formatting values on a chart](./visualization-settings/formatting.md)
- [Dashboard interactivity](../../dashboards/interactive.md)
- [Table metadata editing](../../data-modeling/metadata/metadata-editing.md)
