---
title: Pivot tables
summary: Swap rows and columns, group data, and add subtotals and grand totals, with conditional formatting and heatmaps.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/pivot-table
---

# Pivot tables

> Pivot tables are currently only supported for questions built in the [query builder](../query-builder/editor.md).

Pivot tables allow you to swap rows and columns, group data, and include subtotals in your table. You can group one or more metrics by one or more dimensions.

{% include youtube.html id='yTRzCQeTmO8' %}

## Pivot tables vs. regular tables

Your typical, basic table is a grid of cells. Every dimension (also known as attribute, "group by") is represented by a column. Each record is represented as a row. For example, in the table below, `Source`, `Plan`, and `Created at` are dimensions/attributes for metric values `Sum of Seats` and `Count`:

![Unpivoted table](https://cdn.metabase.com/docs/75501df81e8f67e3732ba6aadea2ec85ea57a6bfac2c88c33ae023057d0d3847/unpivoted-table.png)

A pivot table is a table that has dimensions in both rows and columns, and metric values in the cells. Pivot tables can include summary rows with totals for those dimensions:

![Pivoted table](https://cdn.metabase.com/docs/2e15d6050e4961a2db2e511f235cf7918a294bd2295a64a3fd612c2a1d8bdec8/pivoted-table.png)

The reason they're called pivot tables is because you can rotate ("pivot") a column 90 degrees so that the values in that column become column headings themselves. Pivoting values into column headings is useful when analyzing data across multiple attributes, like time, location, and category. You can pivot multiple rows to columns and vice versa, or not pivot any at all.

Pivot table is the only Metabase visualization type (besides the plain table, of course) that can display several metrics simultaneously along several dimensions.

## How to create a pivot table

To create a pivot table, you'll need to use the query builder. Currently, you can't build pivot tables for questions written in SQL, because Metabase would need to modify your SQL code to calculate subtotals. If you need to use SQL, the workaround here is to create your question in two steps: first do all the complex things you need to do in SQL, save the results as a question, then use that saved SQL question as the starting point for a new query builder question which summarizes that data.

You can also build a pivot table from the results page, in the summarize sidebar. See [Pivot the summary into rows and columns](../query-builder/summarizing-and-grouping.md#pivot-the-summary-into-rows-and-columns).

To build a pivot table in the editor:

1. Create a question in the query builder that has a summary with at least one breakout, for example "`Count` of orders by `Category` and `Month`".

   You can have multiple metrics in the query (for example, "`Count` _and `Average of Total` of orders_ by `Category` and `Month`")

   ![Pivot table notebook](https://cdn.metabase.com/docs/2e3aa633337ab6b9396287d6fd14a3f7d3ae9eb30e7bcb0527da8307bd72ed7c/pivot-table-notebook.png)

2. Click on **Visualize**.
3. To change the visualization to the pivot table, click on the **Visualization** icon in the bottom left and select **Pivot table** in the sidebar.
4. To configure fields displayed as rows and columns in the pivot table, click on the **gear** icon and assign fields to one of three "buckets": **rows**, **columns** or **measures**.

   - **Rows** and **Columns** should contain the dimensions, or breakouts - in other words, the fields you're grouping by, like `Category` or `Created at`.
   - **Measures** should contain your summaries, or metrics - things like `Count` or `Average of Total`.

   ![Pivot table options](https://cdn.metabase.com/docs/951888f0b7943e3f66a6aeaa87ba92219e50befb703d6bd901d66230c2b5b95d/pivot-table-options.png)

   You can put multiple fields in the "rows" and "columns" buckets, but note that the order of the fields changes how Metabase displays the table: each additional field will nest within the previous field.

Currently, all the dimensions and metrics in your query must appear as either rows, columns, or measures in the pivot table (although you can [collapse rows to their totals](#totals-and-grand-totals)). If you don't want to display a breakout or metric in the pivot table, you'll need to remove it from the query - you can't hide it from the pivot table.

## Totals and grand totals

Where it makes sense, Metabase will automatically include subtotals for grouped rows.

![Pivot table options](https://cdn.metabase.com/docs/951888f0b7943e3f66a6aeaa87ba92219e50befb703d6bd901d66230c2b5b95d/pivot-table-options.png)

For example, as in the image above, because we've grouped our rows first by `Source`, then by `Plan`, Metabase will list each plan for each `Source`, and then aggregate the metric(s) for that source.

To collapse a group on a pivot table, you can click on the minus (–) button next to the group's heading (or the plus (+) button to expand it). When you save a pivot table, Metabase will remember which groups were expanded and which were collapsed.

You can ask Metabase to hide the totals by going to pivot table settings (**gear** icon) and toggling off "Show row/column totals".

## Conditional formatting in pivot tables

You can add colors to pivot tables based on conditions, or using a range of values:

![Conditional formatting](https://cdn.metabase.com/docs/8393f899b846bc8c18fd2cea425be50381c3784124d7216c4ba9380e37390301/pivot-conditional-formatting.png)

Metabase won't format totals or grand totals.

Conditional formatting for pivot tables works the same way as for regular tables, so see [Conditional formatting](./table.md#conditional-table-formatting)

## Using pivot tables as heatmaps

You can use conditional formatting in pivot tables to mimic a "heat map" of values by dimensions:

1. Create a query builder question with a summary block that has:

- One metric that defines the intensity of the cells in heatmap
- Two breakouts to define the horizontal and vertical components of the map

2. Visualize the query as a pivot table.
3. Add a **"Color range"** conditional formatting.

For example, to build a heatmap of hourly activity by day of the week, use a query with breakouts by hour of day and day of the week:

![Query for the heatmap](https://cdn.metabase.com/docs/96afc0e3817718e24a0dfc4b72328eebbe493f641882df7887ee101737908e27/heatmap-query.png)

Use pivot table with conditional formatting:

![Pivot table as a heatmap](https://cdn.metabase.com/docs/c9d4807bfe4e5b3626c3f7158a8917beac8f6f4d4b7ee192216925989378c2cb/pivot-table-as-heatmap.png)

## Pivot table exports

There are special considerations when exporting pivot tables as XLSX files. See [Exporting pivot tables](../exporting-results.md#exporting-pivot-tables).

## Pivot table limitations

- All metrics and dimensions specified in the query will be displayed in the pivot table.
- Pivot tables are only available for questions built with the query builder.
- The query builder question must have a summary block.
- Pivot tables have a [size limit](#pivot-tables-have-a-size-limit).

If you must use SQL, and your SQL query doesn't have parameters, you can save that SQL query, then use its [results as the starting point](../native-editor/writing-sql.md#explore-sql-question-results-using-the-query-builder) for a query builder question to build a question. The trick here is to do your aggregation and grouping in the query builder. That is, use the SQL question to grab the raw data you want to work with (maybe [create a model](../../data-modeling/models/models.md)), then start a new question in the query builder to filter, summarize, and group that data.

### Pivot tables have a size limit

Metabase can build a pivot table from up to 200,000 combinations of values. A combination is one set of values from the fields in the pivot table's rows and columns. For example, if your rows have 4 product categories and your columns have 48 months, your pivot table has up to 4 × 48 = 192 combinations.

If the pivot table has more than one metric, Metabase divides the limit between them. For example, with two metrics, the limit is 100,000 combinations.

If a pivot table goes over the limit, Metabase shows a "Too many rows for a pivot table" error instead of the table. To get under the limit, add a filter or remove a field from the rows or columns.

On self-hosted Metabases, admins can change the limit with the [`MB_PIVOT_MAX_RESULT_ROWS`](../../configuring-metabase/environment-variables.md#mb_pivot_max_result_rows) environment variable.

## Further reading

- [Tables](./table.md)
- [Summarizing and grouping](../query-builder/summarizing-and-grouping.md)
- [Exporting results](../exporting-results.md)
- [Troubleshooting question and dashboard visualizations](../../troubleshooting-guide/visualization.md)
