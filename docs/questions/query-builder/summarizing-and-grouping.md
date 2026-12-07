---
title: Summarizing and grouping
summary: Count, add up, or average your data, and break the results out by time, category, or any other column. You can summarize in the query builder's editor, or right on the results page.
---

# Summarizing and grouping

When you ask "how many people are downloading our app every day", you're asking for a **summary** of your data. Metabase builds every summary from two parts:

- [**Aggregations**](#aggregations): The calculations you run on your data, like the count of downloads. Aggregations are often called metrics.
- [**Groupings**](#groupings-breakouts): How you break those aggregations out, like "each day." Groupings are also called breakouts or dimensions.

So to answer the question "how many people are downloading our app each day", you'd aggregate by counting the people - rows in the People table - and then group (or break out) the counts by day.

Most aggregations count rows, or add up or average a number column. Most groupings are by time, place, or category.

You can summarize in two places:

- [In the query builder's editor](#summarize-in-the-query-builder), as a step in your query.
- [On the results page](#summarize-from-the-results-page), in a sidebar next to your table or chart.

In either case, Metabase will summarize after filters and joins specified in the query.

You can add several aggregations at once, like the count of orders and the average order total.


You can also aggregate the results of the aggregation further, like find average of counts.


By default, Metabase limits results of summaries to 10,000 rows. This affects display of results, not what goes into the summary itself - Metabase always). You can change this limit with the environment variable [`MB_AGGREGATED_QUERY_ROW_LIMIT`](../../configuring-metabase/environment-variables.md#mb_aggregated_query_row_limit).

## Aggregations

Aggregation is what determines how you produce one summary number from multiple records. For example, you can just count the records, or sum the values in a certain column for every record, or take the average of values in a column, divide it by the maximum of values and multiply by 100, etc.

Aggregations are often called metrics. Metabase also has a feature called [metrics](../../data-modeling/semantic-layer/metrics.md): official aggregations that your team defines once, so everyone calculates revenue (or anything else) the same way. On this page, we call those _saved metrics_, to tell them apart from aggregations in general.

Metabase has four options for aggregations:

- [Basic functions](#basic-aggregation-functions) - your usual counts and sums and averages and things of that nature;
- [Custom aggregations](#custom-aggregations) - advanced aggregations like conditional counts and sums, or custom formulas like `Average([Total])/Max([Total]) * 100`;
- [Saved measures](../../data-modeling/semantic-layer/measures.md) - named aggregation on a table. For example, formula `Sum([Discount]) / Sum([Subtotal])` can be saved as "Average discount rate" measure, and people can reuse it whenever they're working with the table; See [Measures](../../data-modeling/semantic-layer/measures.md).
- Saved metrics - your team's official numbers. For example, "Net revenue", Sum([Subtotal]) - Sum([Discount]), displayed by month, which people can break out by product category or other columns.

### Basic aggregation functions

- **Count** will just count the number of rows in the results (if you don't add a grouping) or a number of rows in each group.

   You don't need to pass a column to Count - Metabase has no equivalent of SQL's `COUNT(ID)`. **Count** will just count all rows in the results.

   Metabase has a conditional version of Count - like if you want to count only the rows the ID column is not null, you could create a custom aggregation `CountIf(notNull([ID]))`. See [custom expressions](expressions.md).

- **Sum** will sum all the values in the column you specify (ignoring any null values).

   Metabase has a conditional version of Sum - like if you want to sum only the rows for one category, you could create a custom aggregation `SumIf([Category] = 'Doohickey')`. See [custom expressions](expressions.md).

- **Average**, **Variance**, **Standard Deviation**, **Median**, **Max**, **Min** - exactly what you think they are.

   Standard deviation and Median are not supported on some the databases, see [Database features](../../databases/feature-support.md).

- **Number of distinct values...** counts, well, the number of distinct values.his is useful when trying to find out things like how many different _types_ of products were sold last month (not how many were sold in total).

   "Number of distinct values" function will not give you the distinct values themselves - meaning it will tell you that there are 3 categories but won't tell you that they are "Widget", "Gadget", and "Gizmo". In SQL terms, it does `COUNT(DISTINCT([Column]))`, not `DISTINCT([Column])`

   To get just the distinct values from a column (not their number), add a grouping by that column but don't specify any aggregation.

   To get both the distinct values from a column and the number of rows for each value, use the Count aggregation with grouping by the column.

   Metabase has a conditional version of number of distinct values. See [custom expressions](expressions.md).

- **Cumulative sum of…:** and **Cumulative count of rows:** give you a running total of a column and a running total of number of rows.

   You'll need to add a grouping by time for this metric to be useful. The order of groupings matters for these functions, see [Cumulative functions](expressions/cumulative.md).

### Custom aggregations

Metabase comes with more built-in aggregations beyond the basic ones - like conditional aggregations, or [Offset](expressions/offset.md). You can also write your own formulas combining aggregations and other expressions, like `Sum([Subtotal]) / Count()`. See [custom expressions](./expressions.md) and the list of [aggregation functions](./expressions-list.md#aggregations).

To write a formula for custom aggregation, see [Write a formula](#write-a-formula) in the editor, or [Write a formula](#write-a-formula-1) on the results page.

You can reference metrics, measures, and previously defined aggregations in your formula.

### Summarize by saved metrics or measures

If your team has defined [saved metrics](../../data-modeling/semantic-layer/metrics.md) or [measures](../../data-modeling/semantic-layer/measures.md), like your company's official way of calculating revenue, you'll find them under **Metrics** and **Measures**, next to the functions. Saved measures or metrics show up only when the data source for the question (for example, the table that you started with) matches the data source that the measure or metric is attached to.

When you select a measure or metric as the aggregation, Metabase substitutes the measure/metric's formula into your query behind the scenes.

## Groupings (breakouts)

You can group your aggregations by one column, or by several, like by month and by product category. Depending on the groupings you pick, Metabase shows the chart it thinks fits best. So if you group by a date column, you'll see a line chart.

### Group by dates and times

You can group a date column by a unit of time, like hour, day, week, month, quarter, or year. You can also group by the same date column more than once with different units, like by week and by day of the week.

For grouping by week of year, see [Week of year](./expressions/week.md).

### Group by binned numbers and coordinates

When you group by a number column like age, Metabase "bins" the values automatically, so you'll see your aggregations grouped by brackets, like 0–10, 11–20, 21–30, and so on.

Automatic binning splits the range of values into about 8 bins. On self-hosted Metabases, admins can change that number with the [`MB_BREAKOUT_BINS_NUM`](../../configuring-metabase/environment-variables.md#mb_breakout_bins_num) environment variable.

You can pick a number of bins instead. Metabase breaks the range of the data into that number of equal size intervals. Some intervals might end up having no data, and Metabase won't display them. You can't choose your own ranges for bins.

For latitude and longitude columns, Metabase bins the results automatically, using bins that are 10 degrees wide. You can bin by a set number of degrees instead, or turn binning off. On self-hosted Metabases, admins can change the default bin width for latitude/longitude columns with the [`MB_BREAKOUT_BIN_WIDTH`](../../configuring-metabase/environment-variables.md#mb_breakout_bin_width) environment variable.

![Binning options](../images/histogram-bins.png)

Binning works only on databases that support it. See [Database feature support](../../databases/feature-support.md).

### Group by custom columns

To group by something that isn't a column in your data, make a [custom column](./editor.md#custom-columns) and group by that column. This is especially useful if you're labeling data or breaking it into categories that aren't in any of the columns.

For example, to compare large and small orders, you could make a custom column with `case([Total] > 100, "Large", "Small")`, then count the orders grouped by this new custom column. See [custom expressions](./expressions.md) for more on custom columns.

A custom column is different from a [custom aggregation](#custom-aggregations) - you can think of a custom column as just a new column in your raw data, where you add another value to each row separately.  works on each row separately, so it can't use aggregations like `Sum` or `Count`. To group by the result of an aggregation, like grouping customers by how many orders they placed, [summarize again](#summarize-again).

To write the formula, see [Write a formula](#write-a-formula) in the editor, or [Write a formula](#write-a-formula-1) on the results page.


## Summarize in the query builder

In the query builder's [editor](./editor.md), a summary is a step in your query.

![A Summarize step in the editor, with two aggregations, two groupings, and the function picker open](../images/summarize-step.png)

### Add aggregations and groupings

1. In the **Summarize** step, click **Pick a function or metric**, and pick what to calculate. To add another aggregation, click the **+** next to it.

   [Saved metrics](../../data-modeling/semantic-layer/metrics.md) and [measures](../../data-modeling/semantic-layer/measures.md) are in the same list, under **Metrics** and **Measures**.

2. Click **Pick a column to group by**, and pick a column. To group by another column, click the **+** next to it.

   To change how a date column is grouped, hover over the column in the list and click its time unit, like **by month**. To change the bins of a number column, hover over the column and click its binning option.

3. Click **Visualize**.

In the results, each aggregation becomes a column, and so does each grouping. Each combination of grouping values gets its own row. So if you count orders and add up their subtotals, grouped by year and by product category, you get four columns. Filtered to two years and three categories, you get six rows, one for each year and category:

![Results as a table with six rows, filtered to two years and three categories. The grouping columns, Created At: Year and Product → Category, are outlined in purple. The aggregation columns, Count and Sum of Subtotal, are outlined in orange.](../images/summarize-results-table.png)

If Metabase shows a chart, click the **table** icon at the bottom of the page to see the results as a table.

### Change or remove aggregations and groupings

Each aggregation and grouping shows up as a chip in the **Summarize** step.

- **Change an aggregation or grouping**: Click the chip, and pick something else. To change a grouping's time unit or bins, hover over the column in the list and click its time unit or binning option.
- **Remove an aggregation or grouping**: Click the **X** on the chip.

### Write a formula

To summarize or group by something that isn't a column yet, write a [custom expression](./expressions.md).

- **Summarize with a formula**: In the **Summarize** step, click **Pick a function or metric** (or the **+**), and pick **Custom Expression** at the bottom of the list. Write an aggregation, like `Sum([Subtotal]) / Count()`, give it a name, and click **Done**. You can use saved metrics and measures in it.
- **Group by a formula**: Add a [custom column](./editor.md#custom-columns) before the **Summarize** step, with a formula that works on each row, like `case([Total] > 100, "Large", "Small")`. Then group by that column.

To edit a formula, click its chip.

### Summarize again

After you summarize and group, you can summarize _again_. You can also add steps to filter and join in between. For example, your first summarize step could get the count of orders per month, and a second summarize step could get the average of that count, to get the average number of orders per month.

![Multiple summarize steps](../images/multiple-summarize-steps.png)

## Summarize from the results page

You can summarize a table or chart right where you're looking at it, the way you'd build a pivot table in a spreadsheet. Click **Summarize** in the top right of a question to open the summarize sidebar.

![The summarize sidebar, counting orders grouped by month](../images/summarize-sidebar.png)

The sidebar has two sections, plus a list of the fields in your data:

- **Summarize by**: The aggregations you want to calculate, like the count of rows or the sum of a column.
- **Group by**: The columns to break those aggregations out by, like month or product category.

Every change reruns the question. The sidebar and the [editor](./editor.md) build the same query, so what you add in one shows up in the other.

You can't use the summarize sidebar on SQL questions, or on questions you can't edit.

### Add aggregations and groupings

- **Group by a column**: Click the column in the field list. Clicking another column replaces the grouping. To add a column to the grouping instead, Option-click it (Alt-click on Windows and Linux). If **Summarize by** is empty, Metabase counts the rows.
- **Summarize a column**: Drag the column from the field list to **Summarize by**, or type the column's name in **Summarize by**. Metabase sums number columns, and counts the distinct values of other columns.
- **Count rows**: Type "count" in **Summarize by**, and pick **Count of rows**.
- **Use a saved metric or measure**: [Saved metrics](../../data-modeling/semantic-layer/metrics.md) and [measures](../../data-modeling/semantic-layer/measures.md) are at the top of the field list, under **Metrics** and **Measures**. Clicking one replaces what's in **Summarize by**, and Option-clicking one adds it. Saved metrics and measures can't go in **Group by**.

To search the field list, type in the search box at the top of the list. To see more of the results, click the **Hide fields** icon at the bottom of the sidebar.

### Change or remove aggregations and groupings

Each aggregation and grouping shows up as a chip in its section.

- **Change the calculation**: Click the arrow on a chip in **Summarize by**, and pick another function, like average or maximum.
- **Change the time unit or bins**: Click the arrow on a chip in **Group by**, and pick a unit like **Week**, or a number of bins. Less common time units are under **More…**.
- **Move a chip**: Drag it to the other section.
- **Remove a chip**: Click the **X** on the chip.
- **Start over**: Click **Clear all** at the bottom of the sidebar.

### Write a formula

To summarize or group by something that isn't a column yet, write a [custom expression](./expressions.md).

1. In **Summarize by** or **Group by**, type `=`.

   A formula bar opens above the results.

2. Type your formula. For example:

   - In **Summarize by**, write an aggregation, like `Sum([Subtotal]) / Count()`. You can use saved metrics and measures in it.
   - In **Group by**, write a formula that works on each row, like `case([Total] > 100, "Large", "Small")`. Metabase adds it as a [custom column](./editor.md#custom-columns), and groups by it.

3. Press Enter, or click the **checkmark** icon.

To edit a formula, click its chip. To rename it, double-click the chip, or press F2 while the chip has focus.

**Clear all** removes the custom columns that you added in the sidebar. It keeps the custom columns that you added in the editor.

![Writing a formula in the formula bar](../images/summarize-sidebar-formula.png)

### Generate a formula with AI

If your Metabase has [AI set up](../../ai/settings.md), you can describe a formula instead of writing it.

1. In **Summarize by** or **Group by**, type what you want, like "average discount per order".
2. If nothing in your data matches what you typed, pick **Generate "…"** from the list.

Metabase writes the formula, adds it to the section, and reruns the question. In **Summarize by**, the formula is an aggregation. In **Group by**, it's a custom column. You can edit the formula like any other.

To generate formulas, you need the **Chat and NLQ** [AI feature access](../../ai/usage-controls.md#ai-feature-access). Metabase generates formulas with your [mini model](../../ai/settings.md#mini-model), and each formula counts toward your [AI message limits](../../ai/usage-controls.md#what-counts-as-a-message). If Metabase can't generate a formula, like when a description is too long, the list says why.

### Pivot the summary into rows and columns

In the sidebar, you can lay out your aggregations and groupings as a pivot table. For other ways to make a pivot table, see [How to create a pivot table](../visualizations/pivot-table.md#how-to-create-a-pivot-table).

1. Click the **pivot table** icon next to **Group by**.

   The sections become **Values**, **Columns**, and **Rows**.

2. Add aggregations to **Values**, and columns to **Columns** and **Rows**, the same way you would in the other sections.

   Metabase shows the results as a [pivot table](../visualizations/pivot-table.md).

You can also drag a column from the field list to **Create pivot**, at the bottom of the sections. Metabase switches to the pivot table sections, and adds the column to **Rows**.

To turn the pivot table off, click the **pivot table** icon again. The columns in **Rows** move back to **Group by**.

The pivot table icon shows up only if your database supports pivot tables, and only when you're summarizing the last step of the query.

![Building a pivot table in the summarize sidebar](../images/summarize-sidebar-pivot.png)
