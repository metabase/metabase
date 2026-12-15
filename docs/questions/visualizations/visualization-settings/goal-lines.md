---
title: Goal lines
summary: Add a goal line to a chart to compare your data against a target, and get an alert when a time series crosses it.
---

# Goal lines

A goal line is a line across a chart at a value you set, like a sales target. It shows at a glance which data points are above or below the goal.

![A line chart of orders per month with a goal line at 500, and a row chart of orders by product category with a vertical goal line at 1,400](https://cdn.metabase.com/docs/59495128f027c8f79b567e6f6b1654ca2fb5d42c1ba1e2c44291c723b9da7f60/goal-lines-line-and-row.png?w=1784&h=644)

You can add a goal line to:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Row charts](../line-bar-and-area-charts.md#row-charts), where the goal line runs vertically
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Waterfall charts](../waterfall-chart.md)
- [Box plots](../box-plot.md)

To compare a single number to a goal, use a [progress bar](../progress-bar.md) or a [gauge chart](../gauge.md) instead. They have their own goal and range settings.

## Add a goal line

![Goal line on chart](https://cdn.metabase.com/docs/4e5914ee3b8b3e25d996eb4be6723831fd9507c1d13e068e63dd4b5b7acae054/goal-line.png?w=2582&h=733)

1. Click the **gear** icon in the bottom left of the chart.
2. Go to the **Display** tab.
3. Turn on **Goal line**.
4. Enter the **Goal value**, and optionally change the **Goal label**. The label defaults to "Goal".

The goal value is a fixed number. You can't set a goal line from a column or from another question's results.

To see the goal's label and value, hover over the target icon on the goal line. In charts sent by email or Slack, like [dashboard subscriptions](../../../dashboards/subscriptions.md), the goal label appears next to the line instead.

## Get an alert when a chart crosses its goal line

On a line, bar, or area chart with a single metric, you can set up an [alert](../../alerts.md#goal-line-alerts) to send an email or a Slack message when the metric goes above or below the goal line.

You can't set goal line alerts on combo, row, scatter, waterfall, or box plot charts, or on charts with more than one metric.

## Further reading

- [Alerts](../../alerts.md)
- [Progress bars](../progress-bar.md)
