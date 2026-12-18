---
title: Line, bar, area, and row charts
summary: Pick between line, bar, area, row, and combo charts to show change over time or compare values across categories, and learn the settings for each.
redirect_from:
  - /docs/latest/questions/visualizations/line-bar-and-area-charts
  - /docs/latest/questions/sharing/visualizations/combo-chart
  - /docs/latest/questions/visualizations/combo-chart
---

# Line, bar, area, and row charts

Line, bar, and area charts plot values across an x-axis. Row charts are bar charts turned on their side. Pick the type that matches what you want to show:

- **Line chart**: Show how a number changes over time. Use a line chart when you have many x-axis values, since lines stay readable where bars become crowded.
- **Bar chart**: Compare values across categories, or a smaller number of values over time. Bar charts make individual values easier to read and compare than line charts.
- **Area chart**: Show how much each series contributes to a total over time. Stack the areas to see the total across series as well as the individual series.
- **Row chart**: Compare values across categories with long names or many possible values, like vendors or product titles. Horizontal bars leave room for labels that would get cut off or crowded on a bar chart's x-axis.

You can set the display type separately for each series on a chart. A single chart that mixes types is a [combo chart](#combo-charts).

## Line charts

**Line charts** are best for displaying the trend of a number over time, especially when you have lots of x-axis values.

Line charts also work for non-time sequences, like steps in a workflow. Set the [x-axis scale](./visualization-settings/axes.md#scale-x-axis) to **Ordinal**.

On a dashboard, pair a line chart with a [trend chart](./trend.md) to make the latest value easy to read.

### Filter out incomplete time periods

If your data includes the current period, a time series can end in a misleading drop, because the most recent day, week, or month only has partial data. To avoid this, add a filter on your date column and turn off the option to include the current period.

## Bar charts

![Bar chart](https://cdn.metabase.com/docs/77d69ed763b97a37d4c9cee6c8795a7919167746ffacde962a976a988e60139a/bar.png?w=1872&h=1030)

{% include youtube.html id='dp2oeGbBRuA' %}

If you're grouping by a column with a lot of possible values, or values with long names, try a [row chart](#row-charts).

### Histograms

A bar chart grouped by a number is a histogram. Where a regular bar chart compares categories, a histogram shows the distribution of values across a continuous range. Each bar covers a range of values, called a bin, and its height represents the count of records in that bin.

To change the number of bins, see [summarizing and grouping](../query-builder/summarizing-and-grouping.md).

Metabase sets the x-axis scale to **Histogram** automatically, so the bars sit flush against each other to show a continuous range.

![Histogram](https://cdn.metabase.com/docs/47263a46303685db6b76e6d4ab01ce87629a60819d3c815fd9b2839328bbba24/histogram.png?w=2598&h=1106)

## Area charts

**Area charts** are line charts with the area under each line filled in. [Stack them](./visualization-settings/series.md#stack-rows-bars-or-areas) to compare how much each series contributes to a total.

![Four series stacked in an area chart](https://cdn.metabase.com/docs/68285fc86a09537a72d8c24bb5edfc16ca49639a99c2f4651be66ebcd374e031/area.png?w=2126&h=1106)

## Row charts

**Row charts** display bars horizontally, with one row for each value of the column you group by. Use a row chart when you're grouping by a column with a lot of possible values, like a Vendor or Product Title field, or with long values that would get crowded or cut off under a vertical bar chart.

![Row chart](https://cdn.metabase.com/docs/6abe810b3520c0e95f2bebfa1f4dd71de4d0c85b27a73236c61fd07b72626d1a/row.png?w=1756&h=1030)

Rows appear in the same order as your query results, with the first result at the top. To put the largest values at the top, edit your query to sort the result by the metric (e.g. by Count) in descending order.

If Metabase can't fit all the rows on the screen or on the dashboard card, it will combine the remaining rows into a final **Other** row at the bottom. You can hover over the **Other** row to see the data that goes into it.

Metabase always adds up the values in the Other row, even when your metric is an average, minimum, maximum, or another calculation that doesn't make sense to add. If you use one of those, make the card tall enough to show every row, or filter your question to fewer categories. You can also limit the number of rows by adding a [row limit](../query-builder/editor.md#setting-a-row-limit) to your query.

### Row chart limitations

Some chart settings aren't available on row charts:

- **Mixing lines or areas with bars.** Every series on a row chart displays as bars, so you can't turn a row chart into a [combo chart](#combo-charts).
- **Putting each series in its own panel.** The [Stack series](./visualization-settings/series.md#put-each-series-in-its-own-panel) setting isn't available.
- **Trend lines.** You can't add a [trend line](./visualization-settings/trend-lines.md) to show the general direction of your data.
- **A second value axis.** All series share one value axis. You can't move a series to its own axis, or have Metabase add an axis when series have very different ranges. See [Use dual y-axes](./visualization-settings/axes.md#use-dual-y-axes).
- **Showing only some value labels.** When you turn on [values on data points](./visualization-settings/series.md#show-values-on-data-points), Metabase labels every bar. It can't pick a subset of labels to keep the chart legible.
- **Value labels on charts stacked to 100%.** When **Stacking** is set to **Stack - 100%**, the option to show values is hidden.
- **Labels for each segment of a stacked bar.** On a stacked row chart, Metabase labels only the total for each row, not the segment for each series.
- **Time-based or numeric category axes.** Each value of the column you group by gets its own row, in the order of your results, even when you group by a date or a number.
- **Compacting or rotating category labels.** You can only show or hide the labels on the y-axis.
- **Setting the number of tick marks** on the value axis is not supported.
- **Selecting a range to filter.** On line, bar, and area charts, you can drag across the chart to filter the results to that range. Row charts don't support this.

## Combo charts

Combo charts let you combine bars and lines (or areas) on the same chart. Use a combo chart to plot two metrics with very different ranges, like order count against total revenue.

By default, Metabase displays one series as a line and another as a bar. To set the display type or color for each series, see [series settings](./visualization-settings/series.md#change-the-display-type-for-a-series).

![A combo chart with a bar series and a line series](https://cdn.metabase.com/docs/2961f1c52bc3f1f3ffe6f5940f6b90251767e3b88d8eebc65565fb30bc579853/combo-chart.png?w=2588&h=932)

To use a combo chart, your question must have either:

- Two or more metrics in the **Summarize** section, with one or two groupings.

  ![Two metrics with one grouping](https://cdn.metabase.com/docs/d9e27d9c12fbe26d7313a7c126908742b99c743cbf7bbbc4e0d41e9f07556e9e/combo-chart-data-1.png?w=2973&h=1398)

- One metric with two groupings.

  ![One metric with two groupings](https://cdn.metabase.com/docs/33feba1078619bced7ec49aabf82435c5169f978165f4420fa4b2d74b1e65f51/combo-chart-data-2.png?w=2956&h=1394)

## Settings for line, bar, area, and row charts

To open the chart settings, click the **gear** icon in the lower left of the chart. Settings are split across three tabs:

- [Data settings](#data-settings)
- [Display settings](#display-settings)
- [Axes settings](#axes-settings)

## Data settings

In the **Data** tab, you can show, hide, and reorder the chart's series, and set options for each series, like its color, display type, line style, and y-axis position. See [Series and display settings](./visualization-settings/series.md).

## Display settings

Use the **Display** tab to set:

- **Stacking**: Stack bars, areas, or rows on top of each other. See [Stack rows, bars or areas](./visualization-settings/series.md#stack-rows-bars-or-areas).
- **Stack series**: Plot each series in its own panel. See [Put each series in its own panel](./visualization-settings/series.md#put-each-series-in-its-own-panel).
- **Goal line**: Compare your data to a target. On line, bar, and area charts with a single metric, you can also get an alert when the data crosses the goal line. See [Goal lines](./visualization-settings/goal-lines.md).
- **Trend line**: Show the general direction of a time series. See [Trend lines](./visualization-settings/trend-lines.md).
- **Show values on data points**: Label the data points with their values, and choose how the labels are formatted. See [Show values on data points](./visualization-settings/series.md#show-values-on-data-points).
- **Legend position**: Move or hide the legend. See [Chart legends](./visualization-settings/legend.md#move-or-hide-the-legend).

## Axes settings

In the **Axes** tab, you can label the axes, set the y-axis range, and pick a scale for each axis, like a log scale. Row charts have their axes swapped, with the categories on the y-axis. See [Chart axes](./visualization-settings/axes.md).

## Chart legend

For charts with multiple series or breakouts, the legend displays the name and color of each series. You can use the legend to highlight, hide, or drill into a series. To move or hide the legend, set **Legend position** in the **Display** tab. See [Chart legends](./visualization-settings/legend.md).

## Further reading

- [Summarizing and grouping](../query-builder/summarizing-and-grouping.md)
- [Formatting values on a chart](./visualization-settings/formatting.md)
- [Trend charts](./trend.md)
