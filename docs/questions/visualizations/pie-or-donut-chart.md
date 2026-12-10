---
title: Pie and sunburst charts
summary: Show a metric as parts of a whole with a pie chart, or break out multiple levels of categories with a sunburst.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/pie-or-donut-chart
---

# Pie and sunburst charts

A **pie chart** can be used when breaking out a metric by a single dimension. In Metabase, pies are donuts. A **sunburst chart** is a multi-dimensional pie chart with multiple breakouts.

![Pie and sunburst charts](https://cdn.metabase.com/docs/d5b36155747584e3dfbd78d618e6a0a196200f436f00429cae3348aa8e8cb54a/pie-sunburst-demo.png)

## When to use a pie or sunburst chart

Pie charts can be used to visualize a metric as part of a whole. Sunburst charts can be used to visualize hierarchical or nested data, or display multiple levels of categorization.

Pie and sunburst charts work best when the number of possible breakout values is small, like accounts by plan. These charts should only be used to visualize metrics that add up to 100% (like count or sum of total).

Pie charts should be used to communicate a general sense of the relative sizes of breakouts. If precise comparison is important so people can see the exact differences between values, or you have more than a few breakouts (like customers per country), it's usually better to use a bar or row chart.

## How to create a pie or sunburst chart

Pie and sunburst charts display a single metric across one or more breakouts. Both pie/donut charts and sunburst charts are available in the "Pie chart" option in the visualization sidebar.

For a simple pie chart, you'll need a query with a single breakout and metric, for example:

| Type | Sum of Quantity |
| ---- | --------------- |
| Cat  | 23              |
| Bird | 14              |
| Dog  | 35              |

If your query has multiple metrics, you'll be able to choose the metric for the chart in [chart settings](#pie-and-sunburst-chart-settings).

![Plain pie](https://cdn.metabase.com/docs/9d80a9e2f353944e8a2e32d95de0c0f089b4cde6d0da6ff9d5089f533b251b96/plain-pie.png)

For a sunburst (multi-dimensional pie) chart, you'll need a query with up to three breakouts and a numerical metric. Here's an example of a query result with two breakouts, `Type` and `Subtype`:

| Type | Subtype | Sum of Quantity |
| ---- | ------- | --------------- |
| Cat  | Siamese | 4               |
| Cat  | Persian | 12              |
| Cat  | Bengal  | 7               |
| Bird | Crow    | 5               |
| Bird | Parrot  | 9               |
| Dog  | Corgi   | 10              |
| Dog  | Poodle  | 13              |
| Dog  | Bulldog | 7               |
| Dog  | Husky   | 5               |

You can choose which breakouts to assign to the inner, middle, or outer rings of the sunburst chart in [chart "Data" settings](#data-settings). If your query has multiple metrics, you'll also be able to choose which metric to display. Here's the sunburst chart for the example table above:

![Sunburst with two levels](https://cdn.metabase.com/docs/e3af347609f40816847db11360ad085cee3673944edc3301c592493346594a88/sunburst-two-levels.png)

You don't need to include the percentages in your query. Metabase will automatically compute the percentage of the total for each value of the metric (for example, Metabase will compute that 23 Cats make up 31.9% of all pets).

## Pie and sunburst chart settings

To open the chart options, click on the gear icon at the bottom left of the screen. This will open a settings sidebar with **Data** and **Display** tabs.

### Data settings

You can rename, reorder, or remove slices from the inner ring of a sunburst or pie chart. To reorder the pie slices, drag the cards with the slice names. To rename the slices, click on the three dots next to the series name and enter a new name.

To change the color of the pie slices, click on the color circle next to the slice's name. In sunburst charts, you can only change the color of the slices in the _inner_ ring (the slices in the outer rings inherit the colors of their parent slices).

If your query has multiple metrics (columns), you can pick the column that should be depicted on the chart in the **Measure** dropdown.

To format the total displayed in the middle of the chart, click on the three dots next to the metric name in the **Measure** setting. The measure format options — including the "number of decimal places" option — will only apply to the total, and not to the percentage values or labels. To configure the display of the percentage values and labels, go to the [display settings](#display-settings) tab.

![format sunburst](https://cdn.metabase.com/docs/124b5b7900627ebc4769da7210ad2e65e300bd9a25c21b291662ae9fb4227b4f/sunburst-metric-options.png)

### Display settings

You can configure whether to show:

- The legend. To move it, see [Legend position](#legend-position).
- The total in the center of the chart. The format of the total can be changed in the [data settings](#data-settings).
- The labels for the pie slices. The labels for the inner ring slices can be changed in the [data settings](#data-settings).

  For sunburst charts with multiple breakouts, only the inner ring breakout will be displayed in the legend. By default, "Show labels" will be turned on. If you turn off "Show labels", the only way to distinguish slices on a sunburst chart will be to hover over them.

- The percentage values for the slices. If you choose to display percentages **In the legend**, but then set **Legend position** to **Off**, the percentage values won't show up on the chart.

  You can always see percentage values for any slice by hovering over the slice.

To change the number of decimal places in the percentage values, use the **Number of decimal places** setting in the **Display** tab. If you want to change the number of decimal places for the total in the center of the chart, go to [data settings](#data-settings).

![Settings showcase](https://cdn.metabase.com/docs/49051c9329a2d4513ffbdba037a8acaa3794b154a8ea83f6b96fb32ba8af6db7/sunburst-settings-showcase.png)

To make the chart more legible, you can group slices smaller than a certain percentage into one slice by adjusting **Minimum slice percentage**. You'll be able to see the categories and values in the **Other** slice by hovering over it:

![Other slice](https://cdn.metabase.com/docs/1461cc7f86192202f5f75b716b9395ab17eea5cfbc36985315d364293b535698/pie-other-slice.png)

Currently, you can't change the color or label of the **Other** slice.

#### Legend position

To move or hide the legend, go to the **Display** tab and set **Legend position** to:

- **Auto**: Put the legend to the left of the chart on wide cards, or below the chart on tall cards. If the card has no room for the legend, Metabase hides it.
- **Top**, **Bottom**, **Left**, or **Right**: Put the legend on that side. Metabase hides the legend only when the card has no room on that side.
- **Off**: Hide the legend. Any slices you hid by clicking the legend show up again.

Legend items that don't fit go into a **+ N more** list, except when **Auto** puts the legend below the chart. There, the legend wraps onto more rows instead.

[Dashboard subscriptions](../../dashboards/subscriptions.md) and [alerts](../alerts.md) always show the legend, because a chart in an email, a Slack message, or a PDF has no tooltips.

## Limitations and alternatives

Consider using a bar or row chart (or a [stacked bar chart](line-bar-and-area-charts.md#stacking)) or a [pivot table](pivot-table.md) instead of a pie or sunburst chart in the following cases:

- Your data has more than three breakouts
- Your metrics don't add up to 100% (for example, average rating - prefer a gauge chart in that case)
- You have a lot of categories in each breakout
