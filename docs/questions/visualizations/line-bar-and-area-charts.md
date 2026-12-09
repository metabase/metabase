---
title: Line charts, bar charts, and area charts
summary: Pick between line, bar, area, and combo charts to show change over time or compare values across categories, and learn the settings for each.
redirect_from:
  - /docs/latest/questions/visualizations/line-bar-and-area-charts
  - /docs/latest/questions/sharing/visualizations/combo-chart
  - /docs/latest/questions/visualizations/combo-chart
---

# Line charts, bar charts, and area charts

Line, bar, and area charts plot values across an x-axis. Pick the type that matches what you want to show:

- **Line chart**: Show how a number changes over time. Use a line chart when you have many x-axis values, since lines stay readable where bars become crowded.
- **Bar chart**: Compare values across categories, or a smaller number of values over time. Bar charts make individual values easier to read and compare than line charts.
- **Area chart**: Show how much each series contributes to a total over time. Stack the areas to see the total across series as well as the individual series.

You can set the display type separately for each series on a chart. A single chart that mixes types is a [combo chart](#combo-charts).

## Line charts

**Line charts** are best for displaying the trend of a number over time, especially when you have lots of x-axis values.

Line charts also work for non-time sequences, like steps in a workflow. Set the x-axis scale to Ordinal in the [axes settings](#axes-settings).

On a dashboard, pair a line chart with a [trend chart](./trend.md) to make the latest value easy to read.

### Filter out incomplete time periods

If your data includes the current period, a time series can end in a misleading drop, because the most recent day, week, or month only has partial data. To avoid this, add a filter on your date column and turn off the option to include the current period.

## Bar charts

![Bar chart](https://cdn.metabase.com/docs/77d69ed763b97a37d4c9cee6c8795a7919167746ffacde962a976a988e60139a/bar.png)

{% include youtube.html id='dp2oeGbBRuA' %}

If you're trying to group a number by a column that has a lot of possible values, like a Vendor or Product Title field, try visualizing it as a **row chart**. Metabase will show you the bars in descending order of size, with a final bar at the bottom for items that didn't fit.

![Row chart](https://cdn.metabase.com/docs/6abe810b3520c0e95f2bebfa1f4dd71de4d0c85b27a73236c61fd07b72626d1a/row.png)

### Histograms

A bar chart grouped by a number is a histogram. Where a regular bar chart compares categories, a histogram shows the distribution of values across a continuous range. Each bar covers a range of values, called a bin, and its height represents the count of records in that bin.

To change the number of bins, see [summarizing and grouping](../query-builder/summarizing-and-grouping.md).

Metabase sets the x-axis scale to **Histogram** automatically, so the bars sit flush against each other to show a continuous range.

![Histogram](https://cdn.metabase.com/docs/47263a46303685db6b76e6d4ab01ce87629a60819d3c815fd9b2839328bbba24/histogram.png)

## Area charts

**Area charts** are line charts with the area under each line filled in. [Stack them](#stacking) to compare how much each series contributes to a total.

![Four series stacked in an area chart](https://cdn.metabase.com/docs/68285fc86a09537a72d8c24bb5edfc16ca49639a99c2f4651be66ebcd374e031/area.png)

## Combo charts

Combo charts let you combine bars and lines (or areas) on the same chart. Use a combo chart to plot two metrics with very different ranges, like order count against total revenue.

By default, Metabase displays one series as a line and another as a bar. To set the display type for each series, or set the colors for each series, see [Change the display type for a series](#change-the-display-type-for-a-series).

![A combo chart with a bar series and a line series](https://cdn.metabase.com/docs/2961f1c52bc3f1f3ffe6f5940f6b90251767e3b88d8eebc65565fb30bc579853/combo-chart.png)

To use a combo chart, your question must have either:

- Two or more metrics in the **Summarize** section, with one or two groupings.

  ![Two metrics with one grouping](https://cdn.metabase.com/docs/d9e27d9c12fbe26d7313a7c126908742b99c743cbf7bbbc4e0d41e9f07556e9e/combo-chart-data-1.png)

- One metric with two groupings.

  ![One metric with two groupings](https://cdn.metabase.com/docs/33feba1078619bced7ec49aabf82435c5169f978165f4420fa4b2d74b1e65f51/combo-chart-data-2.png)

## Change the display type for a series

You can set the display type for each series independently of the chart type. For example, on a bar chart you can display one series as a line.

In the **Data** tab, click the three-dot menu (**...**) next to a series, then select a **Display type**.

![Setting the display type for a series](https://cdn.metabase.com/docs/187c2082be92c1c1f7d188889c842551105c4dbb0ad3a8eca0c36a1f0775d11c/series-display-type.png)

## Settings for line, bar, and area charts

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

![Line chart options](https://cdn.metabase.com/docs/a24047f62fd0994ac7fe61c7a3db27667da3c3c4b50fdfbdcd260dc15bb5b389/line-options.png)

For each series, you can set:

- Color
- [Display type](#change-the-display-type-for-a-series)
- Y-axis position: Auto, Left, or Right
- Whether to show a trend line for the series
- Trend line color and style, when the series shows a trend line
- Whether to show values for the series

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

On bar and area charts, you can stack series on top of each other within a single chart. In the **Display** tab, set **Stacking** to:

- **Don't stack**: Display each series separately.
- **Stack**: Show the total across series.
- **Stack - 100%**: Show each series' share of the total.

![A stacked bar chart](https://cdn.metabase.com/docs/2e9d73c5ba0f9964409a87b5bf7b7f213f7abdd30fbd5d59cfc813eda02f9934/stacked-bar-chart.png)

![A bar chart stacked to 100%](https://cdn.metabase.com/docs/b22be6b67ad486446c29eb143de00828b5e663d7aeb6c47506cac62b6123cc59/stacked-100.png)

### Stack series

In the **Display** tab, turn on **Stack series** to plot each series in its own panel. The panels stack vertically, and each gets its own y-axis.

To use Stack series, your question must have either:

- **Multiple breakouts**: at least two entries in the grouping block in the query builder or `GROUP BY` clause in SQL.
- **Multiple metrics**: at least two entries in the summarize block, or two aggregation functions in the `SELECT` statement.

![Each series in its own panel](https://cdn.metabase.com/docs/f8637d9ec3b982232d720138ed919a74c15fc8d55040ba3200af1afa06708f27/stacked-series.png)

You can mix bar, line, and area types across panels. See [Change the display type for a series](#change-the-display-type-for-a-series).

![Panels with mixed display types](https://cdn.metabase.com/docs/8b4d50234d7156f21b7a48a25d4a365cc43804b2e29e4a7d23f59af003119e37/stacked-series-mix.png)

When you enable **Stack series**, the **Stacking** options are hidden.

### Goal lines

![Goal line on chart](https://cdn.metabase.com/docs/4e5914ee3b8b3e25d996eb4be6723831fd9507c1d13e068e63dd4b5b7acae054/goal-line.png)

To see the goal's label and value, hover over the target icon on the goal line. In charts sent by email or Slack, like [dashboard subscriptions](../../dashboards/subscriptions.md), the goal label appears next to the line instead.

Goal lines can be used in conjunction with [alerts](../alerts.md) to send an email or a Slack message when your metric crosses this line.

### Trend lines

A trend line shows the general direction of a series over time. Metabase picks the line that best fits your data.

To add a trend line, group your question by a time field and enable the **Trend line** toggle in the **Display** tab.

You can also turn the trend line on or off for individual series. In the **Data** tab, click the three-dot menu (**...**) next to a series and use the **Show trend line for this series** toggle.

Trend lines work with multiple metrics, but they don't work if your question has more than one grouping.

By default, a trend line is solid, and its color is a darker shade of the series color. To change a trend line's color or style, use the **Trend line color** and **Trend line style** settings. The style options are **Solid**, **Dashed**, and **Dotted**.

- **If your chart has one series**, the settings are in the **Display** tab when the **Trend line** toggle is on.
- **If your chart has multiple series**, set the color and style for each series. In the **Data** tab, click the three-dot menu (**...**) next to a series. The settings appear when the **Trend line** toggle in the **Display** tab and **Show trend line for this series** are both on.

![Trend lines](https://cdn.metabase.com/docs/bc5c081fb8e13790ee9b500ba06917f4557ff60d1b1c093fc107e97248e71c68/trend-lines.png)

### Values on data points

To label points on your chart, enable the **Show values on data points** toggle in the **Display** tab. In **Values to show**, choose either **All** or **Some**. When you choose **Some**, Metabase picks which values to display to keep the chart legible.

When values are on, you can turn them off for individual series. In the **Data** tab, click the three-dot menu (**...**) next to a series and disable the **Show values for this series** toggle.

### Autoformatting

For displaying numbers on the chart, Metabase can truncate the numbers to make the chart more legible. For example, Metabase will truncate 42,000 to 42K.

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

## Chart legend

For charts with multiple series or breakouts, the chart legend displays the label and color of each series.

![Legend](https://cdn.metabase.com/docs/01798260ea778dc0f009e08fbe281d4547cec92620a00312957ef04769d31aa6/legend.png)

You can change the color and label for each series and reorder them in [data settings](#data-settings).

You can use the legend to:

- Highlight a series, by hovering over the name of the series in the legend.
- Hide the series, by clicking on the color circle for the series.
- Drill down to individual records for aggregated series, by clicking on the series name.

To permanently hide the series from the chart, use the [data settings](#data-settings).

You can also select a range on the chart to filter results to a specific time period, then drill through to the individual records.

To move or hide the legend, go to the **Display** tab and set **Legend position** to:

- **Auto**: Put the legend below the chart when all the labels fit, or to the right of the chart when they don't fit or the card is short and wide. If neither spot leaves enough room for the chart, Metabase hides the legend.
- **Top**, **Bottom**, **Left**, or **Right**: Put the legend on that side. Metabase hides the legend only when the card has no room on that side.
- **Off**: Hide the legend. Any series you hid by clicking the legend show up again.

If the legend has more items than fit, the extra items go into a **+ N more** list.

[Dashboard subscriptions](../../dashboards/subscriptions.md) and [alerts](../alerts.md) always show the legend, because a chart in an email, a Slack message, or a PDF has no tooltips.

## Further reading

- [Summarizing and grouping](../query-builder/summarizing-and-grouping.md)
- [Trend charts](./trend.md)
