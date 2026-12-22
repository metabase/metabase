---
title: Progress bars
summary: Compare a single number to a goal you set, and get an alert when the metric reaches it.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/progress-bar
---

# Progress bars

**Progress bars** are for comparing a single number to a goal value that you set.

![Progress bar](https://cdn.metabase.com/docs/2169ce180810e27c481b56f1083581adc6b80ef0d71560116cbbd3b1666302aa/progress.png?w=1362&h=356)

## When to use a progress bar

Progress bars are useful when you want to show the movement of a metric toward a goal, like assessing performance of a KPI, or tracking the percentage of completion on a project.

Progress bars give you an option to set up an alert whenever the result of a question reaches the goal set in the progress bar settings. See [Progress bar alerts](../alerts.md#progress-bar-alerts).

## Data shape for the progress bar

To create a progress bar you'll need:

- A query that returns a single row with one or more numeric columns, like "Sum of order quantity". Progress bars don't work with breakouts.

  | Sum of Quantity | Average Quantity | Max Quantity |
  | --------------- | ---------------- | ------------ |
  | 4910            | 17.32            | 173          |

- A goal value. The goal value can be a positive number, a value from another column in the same query, or a value from another question. See [Set progress bar goal](#set-goal-for-a-progress-bar).

  The goal is set in the [chart options](#progress-bar-options).

  ![Progress bar KPI](https://cdn.metabase.com/docs/ab5ba9b6520cff24aa23c027050fa5d7842a8e6369d4bbee0e9b6ae5ec2eb719/progress-bar-elements.png?w=1868&h=742)

## Create a progress bar

Once you've built the query that returns data in the appropriate shape, you can create a progress bar:

1. Visualize the query results.

   By default, Metabase might display results as a table or a number, but you can switch the visualization type.

2. While viewing a visualization, click the **Visualization** button in the bottom left of the screen and switch visualization to **Progress**.

3. To set the bar's goal and metric, click the **gear** icon in the bottom left to open the settings sidebar.
4. In the "Display" bar in the settings sidebar, choose the column to use as a metric and the column or number to use as a goal. See [Set a goal](#set-goal-for-a-progress-bar).

   If your query only returns one number, you can set a constant goal or use a value from another question.

## Set goal for a progress bar

You can set a constant goal (for example, 5000), or take the goal from another column or from another question.

### Use a constant goal

To set a constant goal for the progress bar:

1. While viewing the progress bar, click the **Gear** icon in bottom left to open settings.
2. On the **Display** tab, enter the goal value in the **Goal** field.

### Use another column as the goal

To use another column as the goal, your query has to return both columns in one row:

| Value | Goal |
| ----- | ---- |
| 4910  | 5000 |

If you're using the query builder, you might need to compute both the metric and the goal as aggregations, so [custom aggregations](../query-builder/expressions-list.md#aggregations) might be handy.

For example, if you want to build a progress bar comparing count of orders this year (the metric) vs count of orders last year (the goal) you can make use of [`CountIf()`](../query-builder/expressions/countif.md) to build a query returning conditional counts based on years:

![Conditional counts as metric and goal](https://cdn.metabase.com/docs/9ea9cb03f11e73804c09765bc4651409d5a1f08c603befa5eff648d86306525d/progress-conditional-count.png?w=2484&h=1340)

Note that both columns are computed fields here, one for 2024 and one for the current year.

Once you have a column that you want to use, set it as a goal:

1. While viewing the progress bar visualization, click on the **Gear** icon in bottom left to open settings.
2. On the **Display** tab, select the column you want to serve as the value.
3. Hover over the **Goal** field, and click the **hexagon** icon (**Pick a dynamic value**). Then select **Value from this question** and the column you want to serve as the goal.

![The Display tab of a progress bar's chart settings. The Goal field holds 250000, and a menu under it offers Value from this question and Value from another question](https://cdn.metabase.com/docs/9a3df78728e1cf64ab13c6133a39eb97c99087b0478b9329e1e4ea545710774b/progress-goal-dynamic-menu.png?w=1526&h=712)

### Use another query's result as the goal

You can use the result of another question, metric, or a measure as a goal. Your question needs to return exactly one row of data, and have at least one numeric column (you'll be able to select which column to use as the goal).


To take the goal from a metric, a measure, or a saved question:
1. While viewing the progress bar, click the **Gear** icon in bottom left to open settings.
2. On the **Display** tab, hover over the **Goal** field, and click the **hexagon** icon (**Pick a dynamic value**).
3. Select **Value from another question**, then pick the source. If the source has more than one numeric column, pick the column that holds the goal.

When the result of the source changes, the goal changes with it. The source must return a single row. If Metabase can't get the value, the progress bar shows **Goal: Not set**. For which sources you can use, and how the goal updates, see [Use a value from another question as the goal](./visualization-settings/goal-lines.md#use-a-value-from-another-question-as-the-goal).

## Progress bar options

To open the chart options, click on the gear icon at the bottom left of the screen.

[Format options](./visualization-settings/formatting.md) will apply to both the result of the query and the goal value:

![Progress bar with format applied](https://cdn.metabase.com/docs/3751ee98a79532d9577292f108d40d8014ef3cb9701523c0c15b5248d13ccdc5/progress-with-format.png?w=2096&h=1116)

Formatting the result as a percentage doesn't show it as a percentage of the goal. To do that, calculate the percentage in your query first. See [percentage formatting](./visualization-settings/formatting.md#format).

## Progress bar alerts

You can tell Metabase to send alerts when the progress bar goes above or below the goal. See [progress bar alerts](../alerts.md#progress-bar-alerts).

## Limitations and alternatives

- Progress bars assume that your objective is to _increase_ a metric. If the objective is to decrease or reduce a metric, consider using the [gauge chart](gauge.md).

- Progress bars don't support breakouts. If you'd like to display progress of a metric towards a goal across a breakout, consider using a [bar or line chart with a goal line](./visualization-settings/goal-lines.md).

## Further reading

- [Gauge charts](./gauge.md)
- [Goal lines](./visualization-settings/goal-lines.md)
- Tutorial: [Which chart should I use?](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/visualization/chart-guide)
