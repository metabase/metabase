---
title: Tooltips
summary: Control what people see when they hover over a data point, including values from columns that aren't on the chart.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/tooltips
  - /docs/latest/questions/visualizations/tooltips
---

# Tooltips

When you hover over a data point on a chart in Metabase, you'll see a tooltip about that data.

![Tooltip](https://cdn.metabase.com/docs/2c8ad2da95aee297d876a1a98a7ae4358c07e142c30cbd856433521904995c60/tooltip.png)

## What tooltips show

On line, bar, area, combo, and row charts, the tooltip lists the value of every visible series at the point you hover over, with the series you're hovering over highlighted. On scatterplots and waterfall charts, the tooltip only shows the point you're hovering over.

When the x-axis is a time series, the tooltip also shows the percentage change in each value since the previous period. Metabase only shows the change when the previous data point is exactly one period earlier. For example, if a month is missing from your results, the tooltip for the next month doesn't show a change.

On [stacked charts](./series.md#stack-rows-bars-or-areas), the tooltip shows each series' value and its percentage of the stack, plus a **Total** row. When a stack has both positive and negative values, the tooltip adds **Total positive** and **Total negative** rows, and each percentage is the series' share of the positive or negative total.

When Metabase groups some series or categories into **Other**, like the **Other** row at the bottom of a [row chart](../line-bar-and-area-charts.md#row-charts) or the **Other** slice of a [pie chart](../pie-or-donut-chart.md), hover over **Other** to see what's in it.

## Add columns to tooltips

You can add columns to the tooltips on these charts:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Row charts](../line-bar-and-area-charts.md#row-charts)
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Waterfall charts](../waterfall-chart.md)

This lets you keep a chart simple while still showing extra values on hover. For example, if you have a question with two metrics (i.e., two summarizations, they don't have to be Metabase [metrics](../../../data-modeling/semantic-layer/metrics.md)), like this question that has both the count and average of subtotal:

![Question with multiple summarizations](https://cdn.metabase.com/docs/61ae9d3600f833f5b31f27a351a6df4263c84fe0a9d4abbbea3283727c922218/multiple-metrics.png)

You can display the summarizations like so, with both the count and average on the chart.

![Count and average](https://cdn.metabase.com/docs/e42121b85ad78f9b5fa0aa32dd9c1283bb7ec1c2b380afc52a19762d86fcfe3f/count-and-average.png)

Or you could display one of the metrics on the chart, and include the other metric(s) in the tooltip. To do this, remove one of the metrics from the chart by going to the **Data** tab in the visualization settings and clicking the X on the metric(s) you want to remove.

Then, in the visualization settings, click on the **Display** tab, and add the metric to **Additional tooltip columns**. You can add any column in the question's results that the chart doesn't already plot, like a metric you removed from the chart, or a column you didn't use as the x-axis or y-axis. If every column in the results is already on the chart, Metabase doesn't show the **Additional tooltip columns** setting.

![The Additional tooltip columns setting in the Display tab](https://cdn.metabase.com/docs/5306a651332cd471bcb1fed0100181449c2a3bd46caead0e97277666b61666d3/metrics-in-tooltip.png)

Here we've kept the count on the chart, but now when you hover over a bar on the chart, the tooltip also includes the relevant average.

On scatterplots and bubble charts, Metabase adds every column the chart doesn't plot to the tooltips by default. To show fewer columns, remove them from **Additional tooltip columns**.

Values in tooltips use the formatting of their columns. See [Formatting values on a chart](./formatting.md).

## Tooltips on other charts

Some charts have their own tooltips, and you can't add columns to them:

- [Pie and sunburst charts](../pie-or-donut-chart.md): each slice's percentage of the total.
- [Funnel charts](../funnel.md#how-to-read-a-funnel-chart): how each step compares to the previous step.
- [Box plots](../box-plot.md): the whiskers, quartiles, and median of each box, plus the mean when **Show mean** is on. Hovering over a point shows its value, and whether it's an outlier.
- [Pin maps](../map.md): the other columns in the pin's row. Only maps that use the marker pin type have tooltips.

You can't turn tooltips off, or make the tooltips on a line or bar chart show only the series you hover over. Charts sent in [dashboard subscriptions](../../../dashboards/subscriptions.md) and [alerts](../../alerts.md) don't have tooltips, so Metabase always shows the [legend](./legend.md) on those charts.

## Further reading

- [Series and display settings](./series.md)
- [Chart legends](./legend.md)
- [Formatting values on a chart](./formatting.md)
- [Drill-through](../drill-through.md)
