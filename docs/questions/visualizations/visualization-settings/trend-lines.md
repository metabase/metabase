---
title: Trend lines
summary: A trend line shows the general direction of a series over time, so you can see whether it's going up or down without the noise of individual data points.
---

# Trend lines

![A line chart of orders per month with a dashed trend line, and the Display tab showing the Trend line toggle, Trend line color, and Trend line style](https://cdn.metabase.com/docs/7c3dd78f0b16c36d548d21de3e58be931715012d4b75f86edd747daf43651a7b/trend-lines.png?w=2560&h=1000)

You can add a trend line to:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)

Despite the name, trend lines are not related to the [Trend chart](../trend.md), which shows a single number and how it changed since the previous period.

## Add a trend line

You can add trend lines only when the query results have exactly one date column (for example, a grouping by date), that column is plotted on the x-axis, and the chart isn't grouped by any other column. For example, `Count by Created At` can have a trend line, but `Count by Created At and Category` can't.

In particular, this means you currently can't add a trend line to a scatterplot with two numeric axes.

You can't add trend lines to [row charts](../line-bar-and-area-charts.md#row-charts), [waterfall charts](../waterfall-chart.md), or [box plots](../box-plot.md).

To add a trend line:

1. Click the **gear** icon in the bottom left of the chart.
2. Go to the **Display** tab.
3. Turn on **Trend line**.

If the chart has more than one series, for example Count and Average of Total by month, Metabase adds a trend line for each series, unless you choose to hide them. See [Show multiple trend lines](#show-multiple-trend-lines).

## How Metabase draws a trend line

A trend line is not always a straight line - it's more of a trend curve. To draw a trend line, Metabase tries to fit linear, exponential, logarithmic, and power functions, and then selects the best fit.

![A bar chart of revenue by month that grows faster over time, with a curved dashed trend line](https://cdn.metabase.com/docs/1dc0835956567738aeb3a8273d5e385e2fb447ba4f33fbb990f188fc1740ff57/trend-lines-exponential.png?w=2000&h=654)

The trend line covers the same dates as your data. It doesn't forecast values past the last data point.

If you set the y-axis range yourself, trend lines stay inside that range. See [Chart axes](./axes.md).

## Change a trend line's color and style

By default, a trend line uses a darker shade of the series' color and a solid line.

To change the color or style of the trend line:

On a chart with one series: go to the **Display** tab in the visualization settings and set **Trend line color** and **Trend line style** (**Solid**, **Dashed**, or **Dotted**).

On a chart with more than one series, change each series' trend line separately. See [Show multiple trend lines](#show-multiple-trend-lines).

## Show multiple trend lines

![A combo chart of Count as bars and Average of Total as a line, with a dashed purple trend line for Count and a solid green trend line for Average of Total, and the series menu for Count open on its trend line settings](https://cdn.metabase.com/docs/dd6f3968605986b4eaf0e3fe8994c7465e0ab0929921d9e4b2edf13a6829e132/trend-lines-multiple-series.png?w=3200&h=1294)

When your chart shows multiple series, and those series correspond to different metrics with a shared date dimension (like Count and Average of Total by month), you can add trend lines for each series.

If multiple series correspond to one metric with multiple groupings (like `Count by month and category`) as opposed to multiple metrics, you _cannot_ add multiple trend lines.

To add trend lines to all series on the chart, toggle **Trend line** in the **Display** tab of the visualization settings. See [Add a trend line](#add-a-trend-line).

To hide or configure trend lines for each individual series:

1. Go to the **Data** tab in the visualization settings.
2. Click the three-dot menu (**...**) next to a series.
3. Configure settings:

   - **Show trend line for this series**: Turn this off to hide the trend line for this series only.
   - **Trend line color** and **Trend line style**: Change how this series' trend line looks.

See [Series and display settings](./series.md).

## Trend lines in subscriptions and alerts

Charts in [dashboard subscriptions](../../../dashboards/subscriptions.md) and [alerts](../../alerts.md) include their trend lines.

## Further reading

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Trend chart](../trend.md)
- [Goal lines](./goal-lines.md)
