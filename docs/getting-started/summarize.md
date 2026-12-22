---
title: "Summarize data"
summary: "Use Metabase's summaries to calculate averages, totals, and other metrics"
---

# Summarize data

> Prefer to learn with an AI agent? Check out the [Learn Metabase Claude skill](https://www.metabase.com/learn/cheat-sheets/claude-skill-learn-metabase).

{% include youtube.html id='h_8h4Wyq3VQ' %}

## Introduction

When we have a question like “how many people downloaded our app each day last week?”, we’re asking for a **summary** of the data. In this guide, you'll see all the ways to add summaries to charts and tables in Metabase, and learn some tips and tricks for using summaries in Metabase.

We assume that you already know how to [Ask a question in the query builder](./ask-a-question.md).

## How to think about summaries

Summarizing means combining data from multiple records together and producing a single number, like “average of product ratings”. So you need to determine:

- the numerical **metric** that’s going to be used to combine values: for example, count, sum, or average
- the **column** whose values will be combined: for example, quantity, price, or rating
- (optionally) **breakouts**. They determine the groups that the data is _broken out_ (or _grouped_) **by**. For example, you can compute order quantity grouped/broken out by months, or product rating grouped/broken out by product categories, or both. Breakouts are also often called **dimensions**.

The word “dimension” here is suggestive: for a line or a bar chart, the first breakout will serve as the X-axis.

For example, in Metabase you can find:

- Average of rating:

![Average of rating in the query builder](https://cdn.metabase.com/docs/cc35cd6b9834596e57b1a44c46d5de8e660b9a998f7310e97281aff9f3e82bcb/avg-rating.png?w=1378&h=270)
![Visualization of avg rating as a single number](https://cdn.metabase.com/docs/e8dae5c7a8c94f57e1b70998ab2bd77ce13eed49e25061869d7ac6846ff3d68b/avg-rating-viz.png?w=1400&h=718)

- Average of rating by product category:

![Avg rating by category in the QB](https://cdn.metabase.com/docs/fd5d29638e8076d6c131ff72613acb6398932c0d55fb878bd1f96ed962c3cbd6/avg-rating-by-category.png?w=1468&h=260)
![Avg rating by category as a bar chart](https://cdn.metabase.com/docs/fda8c4247b6921e048b4686f5c7609370eee441bc1605afafd4ec1d3a98a53e8/avg-rating-by-category-viz.png?w=1400&h=718)

- Average of rating by product category for each month:

![Avg rating by category and month QB](https://cdn.metabase.com/docs/f5120aa3124787ce347f62085a41b070085e0e5ae3a6509e6a42b24ec8783087/avg-rating-by-category-and-month.png?w=1468&h=316)
![Avg rating by category and month as a time series](https://cdn.metabase.com/docs/5df5e16b9cf7d0e7c332da5f53028bf72bbe23ed3726483f997e39dc3421066e/avg-rating-by-category-and-month-viz.png?w=1468&h=718)

In all these cases, the metric is `Average`, the column is `Rating`, but adding breakouts creates different summaries and charts.

## Summarize by a column

When viewing a table, you can click on the column header to create a summary of the table by this column. The type of summaries you'll see will vary based on the column type. For example, in the Accounts table in the Sample Database that comes with every new Metabase instance, the Email column offers **Distribution** and **Distinct values**.

![Column header menu with the Distribution and Distinct values summaries](https://cdn.metabase.com/docs/5295ce5499e9d9bc2e493126ab1e06d708b5b8b664ab690174685fc04ef365a2/column-filter.png?w=1100&h=742)

Number columns offer more summaries. For example, click on the Seats column header and select **Avg** to find the average number of seats.

## Summarize a chart or a table

- When viewing a table or a chart, you can click on the "Summarize" button at the top right corner to add summaries to the table or chart.

  You can [summarize and group](../questions/query-builder/summarizing-and-grouping.md#summarize-from-the-results-page) in the **Summarize by** and **Group by** boxes: type a name in a box, or drag a column from the list of fields.

- In the query builder you can add a Summarize block and select metrics, columns, and breakouts. Check out [Ask a question in the query builder](./ask-a-question.md) for a tutorial on the query builder!

## How to pick a chart for your summaries

When you click “visualize” on a question with summaries, Metabase will automatically select a chart that it believes is the most appropriate for your result. For example, if you group by a time series column, Metabase will create a line chart, and if you group by category — a bar chart. In most cases, the chart that Metabase picks will be the best option.

You can change the [chart type](../questions/visualizations/visualizing-results.md). Metabase charts have requirements on the number and the kind of breakouts you can use in summaries that feed into the chart:

| Chart type                             | Breakout requirements                        | Breakouts are used for                                                              |
| -------------------------------------- | -------------------------------------------- | ----------------------------------------------------------------------------------- |
| Number, gauge, and progress charts     | Single number, no breakouts                  | N/A                                                                                 |
| Pie charts                             | 1 breakout                                   | Color of segments                                                                   |
| Waterfall and funnel charts            | 1 breakout                                   | X-axis                                                                              |
| Maps                                   | 1 breakout by a column with geographic data  | Location                                                                            |
| Trend charts                           | 1 breakout by a column with time series data | Time period for comparison                                                          |
| Line, bar, row, area, and combo charts | 1 or 2 breakouts                             | First breakout for the X-axis (or Y-axis for row charts), second breakout for color |
| Pivot tables                           | _at least_ 2 breakouts                       | Rows and columns                                                                    |
| Scatter plots                          | 1 to 3 breakouts                             | First breakout for the X-axis, second for color, and third for the bubble size      |

For example, you'll be able to change a pie chart to a bar chart, but not into a pivot table.

## Summarize with custom expressions

If you want to build summaries that use more complicated functions like median, or incorporate conditions like “Sum up totals for orders with tax”, you can use Metabase’s [Custom expressions](../questions/query-builder/expressions.md).

For example, you can add a summary like this:

```sql
SumIf([Subtotal], [Tax] > 0)
```

Check out our [tutorial on custom expressions](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/questions/custom-expressions) to learn more.

## Summarizing tips

### Group by dates and times

You can group by date and time columns. Metabase will automatically select a granularity to group by: for example, for date columns, it will automatically group by months. You can change the granularity by clicking on the time period:

![Change time series granularity](https://cdn.metabase.com/docs/fdf72d7703156760f1f7119ce0d615ca6115bec23cdff82cd988ea71000a8970/time-granularity.png?w=838&h=658)

### Group by numeric variables

In Metabase, you can group by more than just categories or dates: you can also group by numeric variables, like `Price`. Metabase will bin the numerical variable for you, creating "categories" for grouping:

![Autobin](https://cdn.metabase.com/docs/2fe8dbefd3c0acce7a548b2ba3660cca94ec687cbab50e017f00655753f6e86c/auto-bin.png?w=838&h=658)

If you select "Count" as a metric when grouping by a numeric variable, you'll create a histogram (also known as the distribution chart) of this variable.

![Histogram](https://cdn.metabase.com/docs/541da7ae74abe62366e0468467e3465eda9384b545dc12559ab52083c6c2ae3d/histogram.png?w=3024&h=1502)

### Cumulative summaries

Metabase has two types of cumulative summaries: cumulative sum and count. For every record, they will return the sum or count of all values up to this record in the table.

These summaries work a bit differently from other summaries because the data they return depends on the order of the data in your table.

Let's say you have a table with values by month. Cumulative sum will be computed like this:

| Month    | Value | Cumulative sum |
| -------- | ----- | -------------- |
| July     | 5     | 5              |
| November | 4     | 5 + 4 = 9      |
| March    | 2     | 5 + 4 + 2 = 11 |

But if the order of the months changes (while the values stay the same), then the cumulative sum changes as well:

| Month    | Value | Cumulative sum |
| -------- | ----- | -------------- |
| March    | 2     | 2              |
| July     | 5     | 2 + 5 = 7      |
| November | 4     | 2 + 5 + 4 = 11 |

### Distinct values

Metabase’s “Distinct values” summary returns the _number_ of distinct values in the column. If you want to see the distinct values themselves, you can create any summary with a breakout by that column instead.

For example, if you want to see all the distinct values for product categories, you can ask for the count of rows grouped by product category. This will give you a column with all the distinct category values, and a column with row counts for every category (you can [hide the count column](../questions/visualizations/table.md#rearranging-adding-and-hiding-columns) from the results):

![table with category values and count per category](https://cdn.metabase.com/docs/5e0728733421f385807333aaac294cc4ca33fd769e185df09a3c186686b05bd6/count-distinct.png?w=1868&h=762)

### Note for SQL experts

In SQL, you summarize by adding a function like `COUNT` into a `SELECT` statement — similarly to how you’d add a new column computed based on the values of other columns.

In Metabase, these two operations are distinct: to add a new column, you can use a Custom column block, but to add an aggregation, you use a Summary block.
