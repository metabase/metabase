---
title: Scatterplots and bubble charts
summary: Plot the relationship between two numbers, and add a third as the size of each bubble.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/scatterplot-or-bubble-chart
---

# Scatterplots and bubble charts

Scatterplots show two numeric values per data point, while bubble charts show three by using the size of each dot to represent a third value. In Metabase, both chart types use the same **Scatter** visualization type. Adding a bubble size column turns a scatterplot into a bubble chart.

![Scatter](https://cdn.metabase.com/docs/6ee228a6ba404575d7ac0c4713b2b2d15465ee9e4a770f02406d8888a682e222/scatter.png)

## How to create a scatterplot or bubble chart

You can create a scatterplot or bubble chart from a few different data shapes, depending on whether you want to add bubble sizing or colored series.

### Create a scatterplot

1. Create a question that returns two numeric columns. For example, summarize `Count of orders` and `Average of total` grouped by `Product ID`:

   | Product ID | Count of orders | Average of total |
   | ---------- | --------------- | ---------------- |
   | 1          | 93              | 42.48            |
   | 2          | 98              | 104.48           |
   | 3          | 77              | 52.68            |
   | 4          | 89              | 108.95           |
   | 5          | 97              | 117.08           |

   You can also use one numeric column grouped by a category or time dimension. For example, summarize `Average of total` grouped by `Product Category`:

   | Product Category | Average of total |
   | ---------------- | ---------------- |
   | Gizmo            | 84.12            |
   | Doohickey        | 76.95            |
   | Gadget           | 92.40            |
   | Widget           | 88.27            |

2. In the visualization picker, select **Scatter**.

Each row in the result becomes a single dot on the chart. One column maps to the x-axis and the other to the y-axis.

![Scatterplot example](https://cdn.metabase.com/docs/5acaaeece473c2eec19ea4686f867ddcba4b2bfd7449625e869133f4c85a3c7b/scatterplot-example.png)

### Create a bubble chart

1. Create a question that returns three numeric columns. For example, summarize `Count of orders`, `Average of total`, and `Sum of total` grouped by `Product ID`:

   | Product ID | Count of orders | Average of total | Sum of total |
   | ---------- | --------------- | ---------------- | ------------ |
   | 1          | 93              | 42.48            | 3,950.53     |
   | 2          | 98              | 104.48           | 10,238.92    |
   | 3          | 77              | 52.68            | 4,056.36     |
   | 4          | 89              | 108.95           | 9,696.46     |
   | 5          | 97              | 117.08           | 11,356.66    |

   You can also use two numeric columns grouped by a category or time dimension. For example, summarize `Average of total` and `Sum of total` grouped by `Product Category`:

   | Product Category | Average of total | Sum of total |
   | ---------------- | ---------------- | ------------ |
   | Gizmo            | 84.12            | 425,000      |
   | Doohickey        | 76.95            | 312,400      |
   | Gadget           | 92.40            | 587,200      |
   | Widget           | 88.27            | 401,800      |

   You can also use one numeric column grouped by two category or time dimensions. For example, summarize `Average of total` grouped by `Product ID` and `Product Category`:

   | Product ID | Product Category | Average of total |
   | ---------- | ---------------- | ---------------- |
   | 1          | Gizmo            | 42.48            |
   | 2          | Doohickey        | 104.48           |
   | 3          | Doohickey        | 52.68            |
   | 4          | Doohickey        | 108.95           |
   | 5          | Gadget           | 117.08           |

2. In the visualization picker, select **Scatter**.
3. In chart settings, select a numeric column from the **Bubble size** menu.

Each row in the result becomes a single dot on the chart. One column maps to the x-axis, one to the y-axis, and the bubble size column determines the size of the dot.

![Bubble chart example](https://cdn.metabase.com/docs/2f2c177a90eb230fb56156f4b98a139b408e8ff4d403d034e131b031a26c925d/bubble-chart-example.png)

### Add a category for colored series

1. Create a question with the data shape for a scatterplot or bubble chart. Include a category column for the colored series. For example, summarize `Count of orders` and `Average of total` grouped by `Product ID` and `Product Category`:

   | Product ID | Product Category | Count of orders | Average of total |
   | ---------- | ---------------- | --------------- | ---------------- |
   | 1          | Gizmo            | 93              | 42.48            |
   | 2          | Doohickey        | 98              | 104.48           |
   | 3          | Doohickey        | 77              | 52.68            |
   | 4          | Doohickey        | 89              | 108.95           |
   | 5          | Gadget           | 97              | 117.08           |

2. In the visualization picker, select **Scatter**.

Each category becomes its own colored series. The example chart shows the Gizmo, Doohickey, Gadget, and Widget series.

![Bubble chart colored series example](https://cdn.metabase.com/docs/471add1ab7721db14dfbcb12f55da9fb59a9ab8c2e549c2a9b570636a9ce33f5/bubble-chart-colored-series-example.png)

## Scatterplot and bubble chart settings

To open chart settings, click the **Gear** icon in the bottom left of the visualization.

### Data

In chart settings, click the **Data** tab to configure which columns appear on the chart.

- **X-axis:** The column(s) to plot on the x-axis
- **Y-axis:** The column(s) to plot on the y-axis
- **Bubble size:** The column that determines the size of each dot (leave empty for a standard scatterplot)

### Display

In chart settings, click the **Display** tab to edit how the chart looks.

To compare your data to a target, add a [goal line](./visualization-settings/goal-lines.md).

When the x-axis is a date, you can add a [trend line](./visualization-settings/trend-lines.md).

To plot each colored series in its own panel, turn on **Stack series**. See [Put each series in its own panel](./visualization-settings/series.md#put-each-series-in-its-own-panel).

To show extra information when hovering over a dot, add columns to **Additional tooltip columns**. See [Tooltips](./visualization-settings/tooltips.md#add-columns-to-tooltips).

When your chart has colored series, you can move or hide the [legend](./visualization-settings/legend.md) with **Legend position**, and change each series' name and color in the **Data** tab. See [Series and display settings](./visualization-settings/series.md).

### Axes

In chart settings, click the **Axes** tab to label the axes, set the y-axis range, and pick a scale for each axis. On scatterplots, the y-axis doesn't start at zero by default. To start it at zero, turn off **Unpin from zero**. See [Chart axes](./visualization-settings/axes.md).

## Limitations and alternatives

- If you only have one numeric value to plot, or if you want to show how a value changes over time, consider a [bar chart, histogram, or line chart](./line-bar-and-area-charts.md) instead.
- Scatterplots can become hard to read with very large datasets because of overlapping dots. For large datasets, consider aggregating your data, or using a [heat map](./pivot-table.md#using-pivot-tables-as-heatmaps) or [box plot](./box-plot.md) instead.
- You can't set [alerts](../alerts.md) on goal lines in scatterplots or bubble charts.

## Further reading

- [Box plots](./box-plot.md)
- [Line, bar, area, and row charts](./line-bar-and-area-charts.md)
- [Trend lines](./visualization-settings/trend-lines.md)
- [Chart axes](./visualization-settings/axes.md)
- [Tooltips](./visualization-settings/tooltips.md)
