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
4. Enter the **Goal value**, or [use a value from another question](#use-a-value-from-another-question-as-the-goal). Optionally, change the **Goal label**. The label defaults to "Goal".

To see the goal's label and value, hover over the target icon on the goal line. In charts sent by email or Slack, like [dashboard subscriptions](../../../dashboards/subscriptions.md), the goal label appears next to the line instead.

## Use a value from another question as the goal


You can use a value from another question as the goal. This is useful when you want to reuse the same goal across multiple charts (like if you have "Target revenue" metric), or when you have pre-computed thresholds (like you want to be alerted when your signups are less than 80% of "Average daily sign-ups").

You can also use another question as a source for [progress bar goals](../progress-bar.md#set-goal-for-a-progress-bar).

[Custom visualizations](../custom.md) can't use a value from another question as the goal.

If you're using a question as a source for your goal, the question must return exactly one row, and have at least one numeric column (where your goal will be). There are more restictions on the goal's source, see [Sources that can be used for a goal](#sources-that-can-be-used-for-a-goal).

To use a value from another question as the goal:

1. In the question's visualization settings, go to the **Display** tab.
2.Hover over the **Goal value** field, and click the **hexagon** icon (**Pick a dynamic value**).
2. Select **Value from another question**.
3. Pick a source that has your goal (for example, a question or metric). If your Metabase has any metrics or measures, the list shows only metrics and measures until you search. To find a saved question, type its name in the search box, or click "Browse all".
4. If the source has more than one numeric column, pick the column with the goal value. Metabase lists the numeric columns of the source, with their current values. For a measure, or a source with a single numeric column, Metabase picks the column for you.

![The Goal value menu for a saved question called Sales targets, which lists its columns Monthly orders target at 550 and Monthly revenue target at 48,000](https://cdn.metabase.com/docs/e26ee8eb9f9b166786416f1ceacd8be46a3681d93f6d85d7a4f73d5a8a8e94f3/goal-value-pick-column.png?w=756&h=448)

Once you have a goal configured, you can see the source by hovering over the goal's value. To open the source in a new tab, Cmd/Ctrl + click the value. To go back to a fixed number, click the **Remove value source** icon.

![The Goal value field showing 550, with a tooltip that names the source, Sales targets → Monthly orders target](https://cdn.metabase.com/docs/33a569ddcd5793bf1a526efed37cb3b25ead988c680a9a28aaf7296bea15baf9/goal-value-from-another-question.png?w=756&h=284)

### Sources that can be used for a goal

You can use questions (including SQL question), metrics, or measures for goals.
- The source must return a single row. That's because if there are multiple rows,  Metabase can't tell which value is the goal.
- For a metric, Metabase leaves out the metric's breakouts, so the metric returns a single value. Its filters still apply.
- Models can't be goal sources.
- Questions that use variables can't be goal sources.
- A chart can take its goals from at most 20 sources.

To save a goal, you need permission to view the source. For a measure, you also need permission to query the measure's table.

### How the goal value updates

Metabase gets the goal from its source each time it loads the chart, including in dashboards, alerts, and dashboard subscriptions. Metabase runs the source without dashboard filters, so a filter changes the chart, but not its goal.

Metabase formats the goal like the chart's own values, not like the source. For example, if the source shows 25% but the chart shows counts, the goal shows as 0.25.

If Metabase can't get the value, for example because someone permanently deleted the source, the chart shows without the goal line. In the chart settings, Metabase shows what went wrong under the **Goal value** field.

People who view the chart need permission to view the source to see the goal. On public links, and in guest embeds, everyone who views the chart sees the goal.

In guest embeds, if the embed's token sets a value for any parameter, the chart shows without its goals. A locked parameter often keeps each customer to their own data, but Metabase runs the goal source without it, so the goal could show values from other customers' data.

When you [duplicate a dashboard](../../../dashboards/introduction.md#duplicating-a-dashboard) with **Only duplicate the dashboard** turned off, Metabase also duplicates the questions and metrics that its goals come from, and points the goals at the duplicates. Otherwise, when you duplicate a dashboard or a document, a goal points at a duplicate only if its source is a question saved in that dashboard or document.

## Get an alert when a chart crosses its goal line

On a line, bar, or area chart with a single metric, you can set up an [alert](../../alerts.md#goal-line-alerts) to send an email or a Slack message when the metric goes above or below the goal line.

If the goal comes from another question and Metabase can't get its value when it checks the alert, Metabase doesn't send the alert. Admins can find these failed alerts in [Alerts management](../../../monitor/alerts-management.md).

You can't set goal line alerts on combo, row, scatter, waterfall, or box plot charts, or on charts with more than one metric.

## Further reading

- [Alerts](../../alerts.md)
- [Progress bars](../progress-bar.md)
