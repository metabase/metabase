---
title: Goal lines
summary: Add a goal line to a chart to compare your data against a target, and get an alert when a time series crosses it.
---

# Goal lines

A goal line is a line across a chart at a value you set, like a sales target. It shows at a glance which data points are above or below the goal.

![A line chart of orders per month with a goal line at 500, and a row chart of orders by product category with a vertical goal line at 1,400](https://cdn.metabase.com/docs/59495128f027c8f79b567e6f6b1654ca2fb5d42c1ba1e2c44291c723b9da7f60/goal-lines-line-and-row.png)

You can add a goal line to:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Row charts](../line-bar-and-area-charts.md#row-charts), where the goal line runs vertically
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Waterfall charts](../waterfall-chart.md)
- [Box plots](../box-plot.md)

To compare a single number to a goal, use a [progress bar](../progress-bar.md) or a [gauge chart](../gauge.md) instead. They have their own goal and range settings.

## Add a goal line

![Goal line on chart](https://cdn.metabase.com/docs/4e5914ee3b8b3e25d996eb4be6723831fd9507c1d13e068e63dd4b5b7acae054/goal-line.png)

1. Click the **gear** icon in the bottom left of the chart.
2. Go to the **Display** tab.
3. Turn on **Goal line**.
4. Enter the **Goal value**, or [use a value from another question](#use-a-value-from-another-question-as-the-goal). Optionally, change the **Goal label**. The label defaults to "Goal".

To see the goal's label and value, hover over the target icon on the goal line. In charts sent by email or Slack, like [dashboard subscriptions](../../../dashboards/subscriptions.md), the goal label appears next to the line instead.

## Use a value from another question as the goal

Instead of typing a number, you can take the goal from a metric, a measure, or a saved question. When the result of that source changes, the goal changes with it. For example, keep your monthly sales target in one question, and point the goal lines of several charts at it. When the target changes, you update only that question.

The same option works for [progress bar goals](../progress-bar.md#set-goal-for-a-progress-bar), [gauge ranges](../gauge.md#gauge-chart-settings), and the [conditional colors of a number chart](../numbers.md#conditional-colors).

To use a value from another question:

1. In the **Goal value** field, click the **Pick a dynamic value** icon.
2. Select **Value from another question**.
3. Pick a metric, a measure, or a saved question. If your Metabase has metrics or measures, the list shows only metrics and measures until you search. To find a saved question, type its name in the search box.
4. Pick the column that holds the goal. Metabase lists the numeric columns of the source, with their current values.

The field now shows the source of the goal. To go back to a fixed number, click the **Remove value source** icon. To open the source in a new tab, Cmd/Ctrl + click the value.

### Sources that can be a goal

These rules apply to goals, and to the range bounds of gauges and number charts.

- The source must return a single row. If it returns more rows, Metabase can't tell which value is the goal, and the goal doesn't show.
- For a metric, Metabase leaves out the metric's breakouts, so the metric returns a single value. Its filters still apply.
- Models can't be goal sources.
- Questions that use variables can't be goal sources, and neither can questions built on a question that uses variables. Metabase runs the source without values for its variables.
- A chart can take its goals from at most 20 sources.

To save a goal, you need permission to view the source. For a measure, you also need permission to query the measure's table.

### How the goal value updates

Metabase gets the goal from its source each time it loads the chart, including in dashboards, alerts, and dashboard subscriptions. Metabase runs the source without dashboard filters, so a filter changes the chart, but not its goal.

If Metabase can't get the value, for example because someone deleted the source, the chart shows without the goal line. In the chart settings, Metabase shows what went wrong under the **Goal value** field.

People who view the chart need permission to view the source to see the goal. On public links, and in static embeds and guest embeds, everyone who views the chart sees the goal.

In static embeds and guest embeds, if the embed's token sets a value for any parameter, the chart shows without its goals. A locked parameter often keeps each customer to their own data, but Metabase runs the goal source without it, so the goal could show values from other customers' data.

## Get an alert when a chart crosses its goal line

On a line, bar, or area chart with a single metric, you can set up an [alert](../../alerts.md#goal-line-alerts) to send an email or a Slack message when the metric goes above or below the goal line.

You can't set goal line alerts on combo, row, scatter, waterfall, or box plot charts, or on charts with more than one metric.

## Further reading

- [Alerts](../../alerts.md)
- [Progress bars](../progress-bar.md)
