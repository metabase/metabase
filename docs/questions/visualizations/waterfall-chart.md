---
title: Waterfall charts
summary: Show how a starting value changes through a series of increases and decreases to arrive at a final total.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/waterfall-chart
---

# Waterfall charts

Waterfall charts are a type of bar chart for visualizing data with both positive and negative values. Each bar shows an increase or decrease, and a final bar on the right shows the running total.

![Waterfall chart](https://cdn.metabase.com/docs/4511e2b1f64b21eca30a87baa9420a15dacff18de342682c892f3879765f350a/waterfall-chart.png)

## When to use a waterfall chart

Use a waterfall chart to show how a starting value changes through a series of increases and decreases to arrive at a final total.

Waterfall charts are useful for financial breakdowns, inventory changes, or anywhere you need to show how a value changes step by step.

## Data shape for a waterfall chart

To create a waterfall chart, create a question that returns a single metric grouped by a single dimension, such as time or category.

Waterfall charts work best when each row represents a _change_ in some value rather than the raw value itself. For example, use the change in sales from one month to the next, rather than the monthly sales totals.

Here's the data shape for the example chart above:

| Month    | Change in sales |
| -------- | --------------- |
| January  | 12,500          |
| February | -3,200          |
| March    | 5,800           |
| April    | -1,600          |
| May      | 7,100           |
| June     | 4,200           |

Green bars represent months where sales increased, and red bars represent months where sales decreased. The dark bar at the end shows the net change across all six months.

Here's another example grouped by category instead of time:

| Category  | Net revenue |
| --------- | ----------- |
| Gizmo     | 18,400      |
| Doohickey | -2,100      |
| Widget    | 9,700       |
| Gadget    | -4,500      |

## Build a query for a waterfall chart

Your data might contain raw values like monthly sales totals but not the change in sales from one month to the next:

| Month    | Sales  |
| -------- | ------ |
| January  | 50,000 |
| February | 46,800 |
| March    | 52,600 |

To compute the change from one row to the next, use the `Offset` [custom expression](../query-builder/expressions.md) in a custom aggregation. `Offset` returns the value of an expression from another row, either earlier or later in the result set.

To compute the change in sales from the previous month:

1. On the results page of a query builder question, click **Summarize** to open the summarize sidebar.
2. In **Summarize by**, select **Custom aggregation**, write the formula `Sum([Sales]) - Offset(Sum([Sales]), -1)` in the formula bar, and press Enter. To name the column "Change in sales", double-click its chip.
3. In **Group by**, select **Created At**. To group by month, click the arrow on its chip, and select **Month**.

The resulting question returns the data shape you need for a waterfall chart.

If your data already contains the changes you want to plot (for example, individual transactions with positive and negative amounts), you can skip this step and use the data directly.

## Waterfall chart settings

To open chart settings, click the **Gear** icon in the bottom left of the visualization.

### Display

In chart settings, click the **Display** tab to edit how the chart looks.

You can add a [goal line](./visualization-settings/goal-lines.md) (but you can't set [alerts](../alerts.md) on goal lines in waterfall charts.)

Set the colors for each bar type:

- **Increase color:** The color for bars that represent positive values (defaults to green)
- **Decrease color:** The color for bars that represent negative values (defaults to red)
- **Total color:** The color for the final total bar (defaults to black)

To display the value for the final total bar, enable the **Show total** toggle.

To display values for all bars, enable the **Show values on data points** toggle. See [Show values on data points](./visualization-settings/series.md#show-values-on-data-points).

### Axes

In chart settings, click the **Axes** tab to label the axes, set the y-axis range, and pick a scale for the y-axis. See [Chart axes](./visualization-settings/axes.md).

## Limitations and alternatives

- If your data only contains positive values, or if you don't need to track a running total, consider a [bar chart](./line-bar-and-area-charts.md) instead.
- If you want to show progress toward a single value, consider a [progress bar](./progress-bar.md) or [gauge chart](./gauge.md) instead.
- Waterfall charts only support a single metric grouped by a single dimension. You can't add breakouts or display multiple series.
- You can't set [alerts](../alerts.md) on goal lines in waterfall charts.

## Further reading

- [Line, bar, area, and row charts](./line-bar-and-area-charts.md)
- [Funnel charts](./funnel.md)
- [Chart axes](./visualization-settings/axes.md)
- [Cumulative count and sum](../query-builder/expressions/cumulative.md)
