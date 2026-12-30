---
title: Series and display settings
summary: Rename, recolor, reorder, and hide the series on a chart, change how each series is drawn, stack series, and show values on data points.
---

# Series and display settings

A series is one set of values plotted on a chart, like one line on a line chart, or one section on a stacked bar chart. Think of a series as the set of all values that show up in the same color on a chart.

A chart with multiple metrics has one series for each metric, and a chart with one metric but two groupings has one series for each value of a second grouping. For example, Count of orders by month and by product category has a series for each category.

The following charts let you plot multiple series on one chart:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Row charts](../line-bar-and-area-charts.md#row-charts), which only have some series options. See [series on row charts](#series-on-row-charts).
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Box plots](../box-plot.md)

Waterfall charts display only a single series.

## Show, hide, and reorder series

To configure which series are displayed on the chart, click the **gear** icon in the bottom left of the chart, then go to the **Data** tab.

![A line chart of orders by quarter and product category with the Doohickey series hidden, and the Data tab showing the Add another series picker with Doohickey in it](https://cdn.metabase.com/docs/5bd4f2225e83f1122c3406b71672737379d73ded6c4af078fe63cde27d324405/series-hide.png)

You'll see a list of the chart's series. You can:

- **Hide a series**: Click the **X** next to the series.

  Hiding the series only removes it from the visualization - the data itself will still be available in query results. Don't use series visibility for limiting data access, because people can always edit visualization settings to unhide the series. Use [permissions](../../../permissions/data.md) to control data and querying access, and limit the data retrieved in the query.

- **Show a previously hidden series**: To show a hidden series again, click **Add another series** below the list and pick the series.

  You can only show series that are already in the query results and were previously hidden. For example, if your query returns Count and Average of Total, you can choose to show or hide the Average of Total series by editing visualization settings. If you also wanted to add a Sum of Quantity series to the chart, you'd need to change the query first.

- **Reorder the series**: Drag the series in the list. The chart's [legend](./legend.md) lists the visible series in the same order.

## Change a series name or color

To rename the series on a chart, go to the **Data** tab in visualization settings, click the three-dot menu (**...**) next to the series and type a new name. This will only change the series name in the visualization, not in the query results.

To change the series color, go to the **Data** tab in visualization settings and click the color circle next to a series to pick a new color.

The name and color show up in the chart's [legend](./legend.md) and [tooltips](./tooltips.md).

![A bar chart of orders by year and product category, with the Widget series renamed to Widgets and recolored blue, and the color picker open next to it in the Data tab](https://cdn.metabase.com/docs/f3f73388d125fcbd46c06981fb222bfa7ccf4cfaebe9e5f1507ca2e859a1a635/series-color.png)

## Change the display type for a series

On line, bar, area, and combo charts, you can set the display type for each series independently of the chart type. For example, on a bar chart you can choose to display one series as a line instead of a bar.

In the **Data** tab, click the three-dot menu (**...**) next to a series, then select a **Display type**: **Line**, **Area**, or **Bar**.

![A bar chart by month with three series: Signups as cyan bars, Trials as a purple area that crosses the bars, and Visits as a blue line above both, with the series menu for Visits open and Display type set to Line](https://cdn.metabase.com/docs/5f1bf1c26f6a4e6626f47719b8e5b4ce6d3030caee4849ad30a2e916ecb8d22e/series-display-type.png)

The display type isn't available when the chart is stacked. To mix display types, set **Stacking** to **Don't stack**, or use [Stack series](#put-each-series-in-its-own-panel) to put each series in its own panel.

To see all the options for a series, click the three-dot menu (**...**) next to the series in the **Data** tab.

## Choose Y-axis for the series

On charts with multiple metrics, Metabase can use dual y-axes, and you can tell Metabase which series should use which axis.

On a chart with one metric and a breakout, like Count by month and category, you can also move a series to the right axis, but we don't recommend it. All the series measure the same thing, so putting one of them on a different scale makes the chart misleading.

Choose which side of the chart the series' y-axis goes on: **Left**, **Right**, or **Auto** to let Metabase decide. Putting series on different sides gives each side its own scale, which helps when series have very different ranges. See [Use dual y-axes](./axes.md#use-dual-y-axes).

![A line chart of Count and Average of Total by month, with Average of Total on the right y-axis, and the series menu for Average of Total open with Y-axis position set to Right](https://cdn.metabase.com/docs/99c6654520a9a057aba1407bae6712b2e48b677d7ef56c6f209e190ca758a099/series-y-axis.png)

This option isn't available when you turn on **Stack series**, because each series gets its own panel.

## Line options

For a series displayed as a line or area, you can also set:

- **Line shape**: **Straight**, **Curved**, or **Stepped**.

  ![The same area chart of reviews by month three times, side by side, with the line shape set to Straight, Curved, and Stepped](https://cdn.metabase.com/docs/0fdd5d489e8814d159283452e96b458142e526a512a08721e31165f16597554d/line-shapes.png)

- **Line style**: **Solid**, **Dashed**, or **Dotted**.
- **Line size**: Small, medium, or large.
- **Show dots on lines**: Show a dot for each data point. **Auto** hides the dots when there are too many to fit on the chart.
- **Replace missing values with**: When a data point is missing, draw it as **Zero**, leave a gap in the line (**Nothing**), or connect the points on either side (**Linear interpolated**).

![A line chart of orders by quarter and product category, with the Widget series drawn as a large, curved, dashed line with dots, and the series menu for Widget open on its line options](https://cdn.metabase.com/docs/d07e241e5f7fe4238ecc28a63dc8c346990235666d4e295ba9a130a11199baf1/line-options.png)

## Stacking series

There are two ways to stack series, and both are in the **Display** tab:

- **Stacking** puts bars or areas on top of each other in one chart.
- **Stack series** puts each series in its own panel.

You can only use one of them at a time.

### Stack rows, bars, or areas

When a chart has at least two series displayed as bars, areas, or rows, you can set **Stacking** in the **Display** tab to:

- **Don't stack**: Draw each series on its own.
- **Stack**: Put the series on top of each other, so the top of each stack shows the total across the series.
- **Stack - 100%**: Stretch every stack to the full height of the chart, so each segment shows that series' share of the total.

![Three bar charts of orders by year and product category, side by side: Don't stack with the categories' bars next to each other, Stack with the categories stacked into one bar per year, and Stack - 100% with every year's bar stretched to 100%](https://cdn.metabase.com/docs/080f4e683c3f79725a713644758d8f7716e4031ea11b69133c00a0884401e195/series-stacking.png)

Only rows, bars, and areas stack. If the chart also has series displayed as lines, the lines aren't added to the stack.

Area charts with more than one series are stacked by default.

When a chart is stacked, you can't change a series' [display type](#change-the-display-type-for-a-series).

### Put each series in its own panel

To plot each series in its own panel, turn on **Stack series** in the **Display** tab. The panels are stacked vertically, and each panel has its own y-axis. You can use the **Stack series** option to represent small multiples or faceted charts.

![A chart by month with three panels stacked vertically, each with its own y-axis: Orders as blue bars, Average total as a purple line, and Average discount as green bars](https://cdn.metabase.com/docs/534d855d45492c5983ef053db09361e8708179ffdb00b2ea1283be63a37af183/series-stack-series.png)

**Stack series** is available on line, bar, area, and combo charts and on scatterplots, when the chart has at least two series.

When you turn on **Stack series**:

- The **Stacking** option is hidden.
- You can't set a series' [Y-axis position](#choose-y-axis-for-the-series), because each panel has its own y-axis.
- You can still mix display types, for example, show one series as bars and another as a line.

## Show values on data points

To label each data point with its value, go to the **Display** tab and turn on **Show values on data points**. Then you can choose:

- **Values to show**: **Some** hides labels that would overlap or crowd the chart. **All** shows every label.
- **Auto formatting**: **Compact** shortens numbers, for example, 42,000 becomes 42.0k. **Full** shows the whole number. **Auto** uses compact numbers when they make the labels noticeably shorter.

On charts with **Stacking** set to **Stack** or **Stack - 100%**, you also get options for the labels on stacked bars:

- **Stack values to show**: Label each stack with its **Total**, label each series in the stack (**Segments**), or **Both**. This option is only available with **Stack**.
- **Stack value format**: Show the labels on the segments as **Values** or as **Percentages** of the stack's total.

![A stacked bar chart of orders by year and product category with a value on every segment and a total on top of every stack, and the Display tab with Show values on data points turned on and Stack values to show set to Both](https://cdn.metabase.com/docs/9cfd75e75f8bc7588437b4b927bb364027bb25fb3dd12a3910979317adff2159/show-values-on-data-points.png)

A few charts handle values differently:

- On 100% stacked charts where every series is an area, you can't show values.
- On row charts, you can't show values when the chart is stacked to 100%. The formatting option is called **Value labels formatting**, and it only has **Compact** and **Full**.
- Box plots have their own value options. See [Box plots](../box-plot.md#show-values).

### Show or hide values for one series

When you turn on **Show values on data points** in the **Display** tab and the chart has more than one series, you can turn off the values for this series only. See [Show values on data points](#show-values-on-data-points).

On charts with **Stacking** set to **Stack**, this option is only available when **Stack values to show** is set to **Segments** or **Both**.

![A bar chart by month with Signups as cyan bars without values and Visits as a blue line with values, and the series menu for Signups open with Show values for this series circled and turned off](https://cdn.metabase.com/docs/063093fcfbc7aeeaf89d5a73096df47ad87672c3ea9d24ce373eaf68efa3ae12/series-show-values.png)

## Series on row charts

Every series on a row chart displays as bars, and all series share one value axis. So on row charts, you can only set each series' color and whether to show values for the series.

## Series on box plots

A box plot draws every series as boxes, so you can't change a series' display type or set line options. On box plots, you can rename, recolor, reorder, and hide series, set each series' [Y-axis position](#choose-y-axis-for-the-series), and [turn off values](#show-or-hide-values-for-one-series) for a series. For the box plot's own value options, see [Box plots](../box-plot.md#show-values).

## Further reading

- [Chart axes](./axes.md)
- [Chart legends](./legend.md)
- [Formatting values on a chart](./formatting.md)
- [Line, bar, area, and row charts](../line-bar-and-area-charts.md)
- [Charts with multiple series](../../../dashboards/multiple-series.md)
