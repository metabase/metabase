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

Line charts also work for non-time sequences, like steps in a workflow. Set the x-axis scale to Ordinal in the [axes settings](#axes-settings).

On a dashboard, pair a line chart with a [trend chart](./trend.md) to make the latest value easy to read.

### Filter out incomplete time periods

If your data includes the current period, a time series can end in a misleading drop, because the most recent day, week, or month only has partial data. To avoid this, add a filter on your date column and turn off the option to include the current period.

## Bar charts

![Bar chart](../images/bar.png)

{% include youtube.html id='dp2oeGbBRuA' %}

If you're grouping by a column with a lot of possible values, or values with long names, try a [row chart](#row-charts).

### Histograms

A bar chart grouped by a number is a histogram. Where a regular bar chart compares categories, a histogram shows the distribution of values across a continuous range. Each bar covers a range of values, called a bin, and its height represents the count of records in that bin.

To change the number of bins, see [summarizing and grouping](../query-builder/summarizing-and-grouping.md).

Metabase sets the x-axis scale to **Histogram** automatically, so the bars sit flush against each other to show a continuous range.

![Histogram](../images/histogram.png)

## Area charts

**Area charts** are line charts with the area under each line filled in. [Stack them](#stacking) to compare how much each series contributes to a total.

![Four series stacked in an area chart](../images/area.png)

## Row charts

**Row charts** display bars horizontally, with one row for each value of the column you group by. Use a row chart when you're grouping by a column with a lot of possible values, like a Vendor or Product Title field, or with long values that would get crowded or cut off under a vertical bar chart.

![Row chart](../images/row.png)

Rows appear in the same order as your query results, with the first result at the top. To put the largest values at the top, edit your query to sort the result by the metric (e.g. by Count) in descending order.

If Metabase can't fit all the rows on the screen or on the dashboard card, it will combine the remaining rows into a final **Other** row at the bottom. You can hover over the **Other** row to see the data that goes into it.

Metabase always adds up the values in the Other row, even when your metric is an average, minimum, maximum, or another calculation that doesn't make sense to add. If you use one of those, make the card tall enough to show every row, or filter your question to fewer categories. You can also limit the number of rows displayed

### Row chart limitations

Some chart settings aren't available on row charts:

- **Mixing lines or areas with bars.** Every series on a row chart displays as bars, so you can't turn a row chart into a [combo chart](#combo-charts).
- **Putting each series in its own panel.** The [Stack series](#stack-series) setting isn't available.
- **Trend lines.** You can't add a [trend line](#trend-lines) to show the general direction of your data.
- **A second value axis.** All series share one value axis. You can't move a series to its own axis, or have Metabase add an axis when series have very different ranges.
- **Showing only some value labels.** When you turn on [values on data points](#values-on-data-points), Metabase labels every bar. It can't pick a subset of labels to keep the chart legible.
- **Value labels on charts stacked to 100%.** When **Stacking** is set to **Stack - 100%**, the option to show values is hidden.
- **Labels for each segment of a stacked bar.** On a stacked row chart, Metabase labels only the total for each row, not the segment for each series.
- **Time-based or numeric category axes.** Each value of the column you group by gets its own row, in the order of your results, even when you group by a date or a number.
- **Compacting or rotating category labels.** You can only show or hide the labels on the y-axis.
- **Setting the number of tick marks** on the value axis.
- **Selecting a range to filter.** On line, bar, and area charts, you can drag across the chart to filter the results to that range. Row charts don't support this.

## Combo charts

Combo charts let you combine bars and lines (or areas) on the same chart. Use a combo chart to plot two metrics with very different ranges, like order count against total revenue.

By default, Metabase displays one series as a line and another as a bar. To set the display type for each series, or set the colors for each series, see [Change the display type for a series](#change-the-display-type-for-a-series).

![A combo chart with a bar series and a line series](../images/combo-chart.png)

To use a combo chart, your question must have either:

- Two or more metrics in the **Summarize** section, with one or two groupings.

  ![Two metrics with one grouping](../images/combo-chart-data-1.png)

- One metric with two groupings.

  ![One metric with two groupings](../images/combo-chart-data-2.png)

## Change the display type for a series

You can set the display type for each series independently of the chart type. For example, on a bar chart you can display one series as a line.

In the **Data** tab, click the three-dot menu (**...**) next to a series, then select a **Display type**.

![Setting the display type for a series](../images/series-display-type.png)

## Settings for line, bar, area, and row charts

To open the chart settings, click the **gear** icon in the lower left of the chart. Settings are split across three tabs:

- [Data settings](#data-settings)
- [Display settings](#display-settings)
- [Axes settings](#axes-settings)

## Data settings

In the **Data** tab, you can:

- Show or hide a series.
- Reorder the series in the chart's legend.
- Set options for individual series.

### Series options

To set options for a series, click the three-dot menu (**...**) next to the series in the **Data** tab.

![Line chart options](../images/line-options.png)

For each series, you can set:

- Color
- [Display type](#change-the-display-type-for-a-series)
- Y-axis position: Auto, Left, or Right
- Whether to show a trend line for the series
- Whether to show values for the series

On row charts, you can only set each series' color and whether to show values for that series.

For line and area series, you can also set:

- Line shape
- Line style
- Line size: Small, Medium, or Large
- Whether to show dots on the lines (the dots represent the actual data points plotted on the chart)
- How to replace missing values: Zero, Nothing (just a break in the line), or Linear interpolated

## Display settings

Use the **Display** tab to set:

- [Stacking](#stacking)
- [Stack series](#stack-series)
- [Goal lines](#goal-lines)
- [Trend lines](#trend-lines)
- [Values on data points](#values-on-data-points)
- [Autoformatting](#autoformatting)
- [Legend position](#chart-legend)

### Stacking

On bar, area, and row charts, you can stack series on top of each other within a single chart. In the **Display** tab, set **Stacking** to:

- **Don't stack**: Display each series separately.
- **Stack**: Show the total across series.
- **Stack - 100%**: Show each series' share of the total.

![A stacked bar chart](../images/stacked-bar-chart.png)

![A bar chart stacked to 100%](../images/stacked-100.png)

### Stack series

In the **Display** tab, turn on **Stack series** to plot each series in its own panel. The panels stack vertically, and each gets its own y-axis.

To use Stack series, your question must have either:

- **Multiple breakouts**: at least two entries in the grouping block in the query builder or `GROUP BY` clause in SQL.
- **Multiple metrics**: at least two entries in the summarize block, or two aggregation functions in the `SELECT` statement.

![Each series in its own panel](../images/stacked-series.png)

You can mix bar, line, and area types across panels. See [Change the display type for a series](#change-the-display-type-for-a-series).

![Panels with mixed display types](../images/stacked-series-mix.png)

When you enable **Stack series**, the **Stacking** options are hidden.

### Goal lines

![Goal line on chart](../images/goal-line.png)

To see the goal's label and value, hover over the target icon on the goal line. In charts sent by email or Slack, like [dashboard subscriptions](../../dashboards/subscriptions.md), the goal label appears next to the line instead.

Goal lines can be used in conjunction with [alerts](../alerts.md) to send an email or a Slack message when your metric crosses this line.

### Trend lines

A trend line shows the general direction of a series over time. Metabase fits a few kinds of curves to your data (linear, exponential, logarithmic, and power) and shows the one that fits best, so trend line is not always a straight line.

![Trend lines](../images/trend-lines.png)

Trend lines work on line, area, and bar charts grouped by a single datetime dimension. Trend lines don't work on row charts, or on bar, line, or area charts with more than one grouping.

To add a trend line to a bar, line, or area chart with a single datetime dimension:
1. When viewing the chart, click the **gear** in the lower left to open **Settings**.
2. In the Settings sidebar, switch to **Display** tab g
3. Toggle **Trend line**.

If your query returns multiple metrics (for example, both Sum and Average of Total over time), you can hide or show trend lines for individual series: in the **Data** tab, click the three-dot menu (**...**) next to a series and use the **Show trend line for this series** toggle.

### Values on data points

To label points on your chart, enable the **Show values on data points** toggle in the **Display** tab. In **Values to show**, choose either **All** or **Some**. When you choose **Some**, Metabase picks which values to display to keep the chart legible.

When values are on, you can turn them off for individual series. In the **Data** tab, click the three-dot menu (**...**) next to a series and disable the **Show values for this series** toggle.

### Autoformatting

For displaying numbers on the chart, Metabase can truncate the numbers to make the chart more legible. For example, Metabase will truncate 42,000 to 42K.

On row charts, this setting is called **Value labels formatting**, and it appears only when you turn on values on data points. Choose **Compact** to truncate numbers, or **Full** to show them in full. Row charts don't have the **Auto** option.

## Axes settings

Here you'll find additional settings for configuring your x and y axes (as in axis, not battle axe).

### X-axis

- Show label (the label for the axis).
- Rename the axis.
- Show lines and tick marks: **Hide**, **Show**, **Compact**, **Rotate 45°**, or **Rotate 90°**.
- Scale: **Timeseries**, **Linear**, **Histogram**, or **Ordinal**, depending on what you group by. Ordinal lists every value in the series along the x-axis. Use ordinal when you're plotting steps in a sequence.

### Y-axis


- Show label (the label for the axis).
- Rename the axis.
- Split y-axis when necessary.
- Auto y-axis range. When not toggled on, you can set the y-axis range (its **Min** and **Max** values).
- Scale: **Linear**, **Power**, or **Log**. Use a log scale to show the rate of change over time, like when your data grows or shrinks exponentially.
- Show lines and tick marks: **Hide** or **Show**.
- Number of tick marks.

### Axes on row charts

On row charts, the y-axis runs down the left side and lists the categories. The x-axis runs along the bottom and shows the values.

For the y-axis (categories), you can:

- Show label (the label for the axis).
- Rename the axis.
- Show lines and marks: **Hide** or **Show**.
- Scale: **Ordinal** only, which gives each category its own row.

For the x-axis (values), you can:

- Show label (the label for the axis).
- Rename the axis.
- Auto x-axis range. When not toggled on, you can set the x-axis range (its **Min** and **Max** values).
- Scale: **Linear**, **Power**, or **Log**. Use a log scale when your values span very different orders of magnitude, so small values don't disappear next to large ones.
- Show lines and marks: **Hide** or **Show**.

## Chart legend

For charts with multiple series or breakouts, the chart legend displays the label and color of each series.

![Legend](../images/legend.png)

You can change the color and label for each series and reorder them in [data settings](#data-settings).

You can use the legend to:

- Highlight a series, by hovering over the name of the series in the legend.
- Hide the series, by clicking on the color circle for the series.
- Drill down to individual records for aggregated series, by clicking on the series name.

To permanently hide the series from the chart, use the [data settings](#data-settings).

On line, bar, and area charts, you can also select a range on the chart to filter results to a specific time period, then drill through to the individual records. Row charts don't support selecting a range.

To move or hide the legend, go to the **Display** tab and set **Legend position** to:

- **Auto**: Put the legend below the chart when all the labels fit, or to the right of the chart when they don't fit or the card is short and wide. If neither spot leaves enough room for the chart, Metabase hides the legend.
- **Top**, **Bottom**, **Left**, or **Right**: Put the legend on that side. Metabase hides the legend only when the card has no room on that side.
- **Off**: Hide the legend. Any series you hid by clicking the legend show up again.

If the legend has more items than fit, the extra items go into a **+ N more** list.

[Dashboard subscriptions](../../dashboards/subscriptions.md) and [alerts](../alerts.md) always show the legend, because a chart in an email, a Slack message, or a PDF has no tooltips.

## Further reading

- [Summarizing and grouping](../query-builder/summarizing-and-grouping.md)
- [Trend charts](./trend.md)
