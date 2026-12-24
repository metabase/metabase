---
title: Chart legends
summary: Highlight, hide, or drill into a chart's series from its legend, rename and recolor series, and choose where the legend goes.
---

# Chart legends

A chart's legend shows the name and color of each series.

![Legend](https://cdn.metabase.com/docs/f07d1e8d4fda6b47d589d0cf3fbd941fd6bfa2b0abcb77a8920d2da7e80cfdbd/legend.png)

These charts have a legend that lists their series:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Row charts](../line-bar-and-area-charts.md#row-charts)
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Box plots](../box-plot.md)
- [Funnel charts](../funnel.md), when **Funnel type** is set to **Bar chart**

These charts only show a legend when they need more than one color to represent the data: for example, a chart with two metrics, or a chart grouped by a second column, like Count by Created At and Category.

[Pie and sunburst charts](#pie-and-sunburst-chart-legends) and [region maps](#region-map-legends) have their own kind of legend.

## Use the legend to explore a chart

![A stacked bar chart with four series in the legend: Doohickey and Gadget are hidden, and Widget is highlighted, so Gizmo's bars are dimmed](https://cdn.metabase.com/docs/eed4823e4c6ed97a1d565cf85bcef90e1e6a418947d778874c0935539334b2dd/legend-explore.png)

On most charts, you can use the legend to:

- **Highlight a series**: Hover over the series' name in the legend to highlight the series on the chart and dim the others.
- **Hide a series**: Click the color square next to the series' name. Click it again to bring the series back. You can't hide the last visible series.

  Hiding a series from the legend only lasts until you leave the chart. To remove a series from the chart for good, hide it in the [series settings](./series.md).

- **Drill through**: Click the series name to explore more about the series. What happens depends on the series:

  - For a series from a breakout, like Widget in Count by Created At and Category, Metabase shows the [drill-through](../drill-through.md#legend-items) options for the whole series, like viewing its records.
  - For a series that's a separate metric, like Count next to Average of Total, nothing happens in a question. On a dashboard, Metabase opens the question.
  - On a dashboard card that combines several questions, Metabase opens the question the series comes from.

## Change a series' name, color, or order in the legend

On most charts, the name, color, and order of series in the legend comes from [Series and display settings](./series.md).

To rename a series, go to the **Data** tab in the chart's visualization settings and click the three-dot menu (**...**) next to the series. To change its color, click the color circle next to the series.

To reorder series on the legend, drag the series in the list in the **Data** tab in the chart's visualization settings.

On region maps, the legend shows ranges for the map's metric values. You can't edit the legend on region maps.

## Move or hide the legend

![The same line chart of Count and Sum of Quantity, with the legend at the bottom and on the right](https://cdn.metabase.com/docs/b13df8c8272bce12858ac992b79d4b07b894032e8b316a1effd95ee3d8325fae/legend-position.png)

To change the legend's position or hide the legend:

1. Click the **gear** icon in the bottom left of the chart to open visualization settings.
2. Switch to the **Display** tab.
3. Set **Legend position**:

   - **Auto**: Put the legend below the chart when all the labels fit, or to the right of the chart when they don't fit or the card is short and wide. If neither spot leaves enough room for the chart, Metabase hides the legend.
   - **Top**, **Bottom**, **Left**, or **Right**: Put the legend on that side. Metabase hides the legend only when the card has no room on that side.
   - **Off**: Hide the legend. Any series you hid by clicking the legend show up again.

If the legend has more items than fit, the extra items go into a **+ N more** list.

On most charts, [dashboard subscriptions](../../../dashboards/subscriptions.md) and [alerts](../../alerts.md) show the legend below the chart, whatever **Legend position** is set to. Treemaps, which don't have a legend in Metabase, get one in subscriptions and alerts.

## Pie and sunburst chart legends

On pie charts, the legend lists each slice. On sunburst charts, it lists only the slices in the inner ring. The legend also shows each slice's percentage. To move the percentages onto the chart or turn them off, see [pie chart display settings](../pie-or-donut-chart.md#display-settings).

![A sunburst chart with its legend to the left of the chart, and the Legend position dropdown open in the Display tab](https://cdn.metabase.com/docs/8f7fb1a0287d913067aab4b6c7bfac270f708da672848f09fc952ead91ac580d/legend-sunburst.png)

- **Highlight a slice**: Hover over the slice's name in the legend.
- **Hide a slice**: Click the color square next to the slice's name. Click it again to bring the slice back. You can't hide the last visible slice.

The legend on pie charts doesn't have drill-through. To change a slice's name or color, see [pie chart data settings](../pie-or-donut-chart.md#data-settings).

**Legend position** has the same options as on other charts, but **Auto** works differently: it puts the legend to the left of the chart on wide cards, or below the chart on tall cards. Below the chart, the legend wraps onto more rows instead of using a **+ N more** list. If the card has no room for the legend, Metabase hides it.

In dashboard subscriptions and alerts, the legend goes beside the chart or below it, depending on the shape of the chart.

## Region map legends

On [region maps](../map.md), the legend shows the range of values for each color on the map. Pin maps and grid maps don't have a legend.

![A map of US states shaded by number of customers, with a legend of five value ranges to the left of the map](https://cdn.metabase.com/docs/0dc2e5277e0731fe2f3b98606d672947cb03bf54c8e762e2e6c6d89f73770d25/legend-region-map.png)

You can't hide items or drill through from a region map's legend, and you can't change the values displayed in region map legend.

## Further reading

- [Series and display settings](./series.md)
- [Tooltips](./tooltips.md)
- [Drill-through](../drill-through.md)
- [Charts with multiple series](../../../dashboards/multiple-series.md)
