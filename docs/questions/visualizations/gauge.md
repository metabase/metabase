---
title: Gauge chart
summary: Show a single number against colored ranges you define, for progress or status against thresholds.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/gauge
---

# Gauge chart

Ah, **gauges**: you either love 'em or you hate 'em. …Or you feel "meh" about them, I guess. Whatever the case, gauges allow you to show a single number in the context of a set of colored ranges that you can specify.

![Gauge](https://cdn.metabase.com/docs/90e75a26515bce387bb44dd4c843849bb2986e0e07b80dc9acc7f44fa9a43adb/gauge.png)

## When to use a gauge chart

A gauge chart is useful when you want to show progress or status across different categories.
They're helpful for performance metrics, risk assessments, or any metric that has distinct thresholds.

## How to create a gauge chart

To build a gauge chart, you'll need:

- A query that returns a single number:

  | Sum of Quantity |
  | --------------- |
  | 4910            |

  You can also use a query that returns several metrics in a single row:

  | Sum of Quantity | Average Quantity | Max Quantity |
  | --------------- | ---------------- | ------------ |
  | 4910            | 17.32            | 173          |

  In this case, the gauge chart will use the metric in the first column ("Sum of quantity"). To change the metric, go to the editor and drag the metric you want to the first position in the Summarize block.

- One or more ranges for the metric, for example "Low", "Medium", "High". A range boundary can be a number, a value from another column of the same query, or a value from another question. See [Gauge chart ranges](#gauge-chart-ranges).

![Gauge chart](https://cdn.metabase.com/docs/2f5bb1f46b01a2af7fa5aa5a05b27aeac1ab51b0e45c6c0ce4a669ff7fe8855a/gauge-labeled.png)

## Gauge chart ranges

You can set the ranges, their colors, and optional labels in chart settings.

To open the chart settings, click on the **Visualization** icon at the bottom left of the screen.


You can set ranges based on:
- Constant numbers
- Values from another column in the same question
- Values from a different question

Using values from a different question is useful when your thresholds are computed based on another metric, or when you reuse thresholds in several charts.

To take a range boundary from your data instead of typing a number, hover over the **Min** or **Max** field of the range, and click the **hexagon** icon (**Pick a dynamic value**). Then select a column with **Value from this question**, or pick a metric, a measure, or a saved question with **Value from another question**. Not every question can be a source: the rules are the same as for [goal lines](./visualization-settings/goal-lines.md#sources-that-can-be-used-for-a-goal). If Metabase can't get a boundary's value from another question, the gauge leaves out that range.

Metabase gets a boundary from another question each time it loads the gauge. It runs that question without dashboard filters, so a filter changes the gauge's value, but not its ranges.

People who view the gauge need permission to view the source to see the range.

On public links, and in guest embeds, everyone who views the gauge sees the range, unless the embed's token sets a value for any parameter. A locked parameter often keeps each customer to their own data, but Metabase runs the source without it, so in that case the gauge leaves out every range with a boundary from another question.

## Gauge chart formatting

[Format options](./visualization-settings/formatting.md) will apply to both the result of the query and the range boundaries:

![Gauge format options](https://cdn.metabase.com/docs/78daa69e00152828a39937e9fea9eff73ebc257a868616e2d21f355bce665ec6/gauge-format.png)

In particular, the gauge chart will apply the "Multiply by a number" option to the range boundaries. So if you want to show a range from 2000 to 4000 on the chart, you can set "Multiply by a number: 1000", then set the underlying range to be from 2 to 4.

Formatting the result as a percentage doesn't show it as a percentage of the gauge's range. To do that, calculate the percentage in your query first. See [percentage formatting](./visualization-settings/formatting.md#format).

## Limitations and alternatives

- If you want to show progress of a metric within a single range, consider using the [progress bar](./progress-bar.md) instead.

- Metabase doesn't support setting alerts for when a metric moves from one region of the gauge chart to another. Consider using a [progress bar](./progress-bar.md) to create an alert when your metric reaches a certain value.

- Gauge charts don't support breakouts. Depending on your use case, consider using a [bar chart with a goal line](./visualization-settings/goal-lines.md).

## Further reading

- [Progress bars](./progress-bar.md)
- [Number charts](./numbers.md)
- [Trend charts](./trend.md)
- [Goal lines](./visualization-settings/goal-lines.md)
