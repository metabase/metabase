---
title: Chart axes
summary: Label your chart's axes, set their range and scale, and control the lines and tick marks on line, bar, area, row, scatter, waterfall, and box plot charts.
---

# Chart axes

Charts that plot values against an x-axis and a y-axis share a set of axis settings. You can configure axes on the following charts:

- [Line, bar, area, and combo charts](../line-bar-and-area-charts.md)
- [Row charts](../line-bar-and-area-charts.md#row-charts), with the axes swapped. See [axes on row charts](#axes-on-row-charts).
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
- [Waterfall charts](../waterfall-chart.md)
- [Box plots](../box-plot.md)

To change the axes settings, click the **gear** icon in the bottom left of the chart, then go to the **Axes** tab. Which options you see depends on the chart and on your data. For example, Metabase only offers a log scale on the x-axis when you group by a number.

To change how the values on an axis are formatted, like displaying values as a percentage, format the column instead. See [Formatting values](./formatting.md).

## X-axis settings

![X-axis settings in the Axes tab: Show label, Label, Show lines and tick marks, and Scale](https://cdn.metabase.com/docs/960410a49f1e24b75c3648bad5699e9ed37b403a95be9b697dc5bf21a40e7e30/axes-settings-x-axis.png)

(Or y-axis settings for row charts, see [axes on row charts](#axes-on-row-charts)).

### Show label (x-axis)

Choose **On** to show a label under the x-axis, **Off** to hide it, or **Auto** to let Metabase decide based on the size of the chart.

### Label (x-axis)

The text of the x-axis label. By default, Metabase uses the name of the column you grouped by.

### Show lines and tick marks (x-axis)

How to display the axis line, tick marks, and the labels for each value on the axis:

- **Hide**: Hide the line, tick marks, and value labels.
- **Show**: Show the line, tick marks, and value labels. When you group by categories or by ranges of numbers (an ordinal or histogram scale) and the value labels overlap, Metabase rotates them to fit, or hides them if they still don't fit.
- **Compact**: Show the line and tick marks, and shorten the value labels. Metabase abbreviates numbers (20,000 becomes 20.0k) and the names of months and days (September 2018 becomes Sep 2018). Compact never rotates the labels.
- **Rotate 45°** or **Rotate 90°**: Rotate the value labels, so that long labels fit.

![The same box plot with the x-axis lines and tick marks set to Show, Hide, and Rotate 45°](https://cdn.metabase.com/docs/d12f268ee150f7bdd27170ce0e835cf876c68b3856956688a09d5c102921b1f3/axes-x-axis-lines-and-tick-marks.png)

### Scale (x-axis)

How Metabase spaces values along the x-axis.

![The same bar chart of orders by month, with March and April missing. On a Timeseries scale, the missing months leave a gap. On an Ordinal scale, the remaining months sit next to each other.](https://cdn.metabase.com/docs/863bc094571eade65eef6d9766ffb78c94c307a0fd9981e4e79b978d0cac0495/axes-x-axis-timeseries-vs-ordinal.png)

![The same bar chart of orders grouped by order total in ranges of 20. On a Histogram scale, the bars sit flush against each other. On an Ordinal scale, each range is a separate bar with its own label.](https://cdn.metabase.com/docs/0ad53a140079cea1246c8b7beec70c3f38455a69178918b353c883fd237de6c6/axes-x-axis-histogram-vs-ordinal.png)

Which scales are available depends on the data type:

- **Timeseries**: For dates only. Metabase spaces the values by time, and leaves gaps for missing time periods.
- **Linear**: For numbers only. Metabase places the x-axis values like on a number line, so the distance between two points matches the difference between their values. For example, if you group by a column with the values 1, 2, and 10, the 1 and 2 sit close together, with a bigger gap before 10. If you want to present number values on the x-axis as categorical (without gaps), use **Ordinal** scale instead.
- **Power**: For numbers only. Metabase places the values on the axis by their square root, which spreads out small values and squeezes together large ones.
- **Log**: For numbers only. Metabase spaces 1, 10, 100, and 1,000 evenly, so small values don't get crowded together next to large ones.
- **Histogram**: For numbers grouped into ranges. Metabase draws the bars flush against each other. See [histograms](../line-bar-and-area-charts.md#histograms).
- **Ordinal**: For any column. Metabase gives each value the same amount of space, in the order of your results. Use ordinal for steps in a sequence, or to avoid gaps for missing time periods.

Box plots only use the ordinal scale.

## Y-axis settings

![Y-axis settings in the Axes tab, including axis labels, Split y-axis when necessary, Auto y-axis range, Unpin from zero, Scale, and tick mark options](https://cdn.metabase.com/docs/b5ac8d375a7e569b203d524973db1686f13989ef9eaebda179ca986ad14bbbca/axes-settings-y-axis.png)

### Show label (y-axis)

Choose **On** to show a label next to the y-axis, **Off** to hide it, or **Auto** to let Metabase decide based on chart size.

### Label (y-axis)

The text of the y-axis label. For questions built in the query builder, Metabase uses the name of the metric (e.g. Count) by default.

When the chart has dual (split) y-axes, you can set the **Left axis label** and the **Right axis label** separately.

### Split y-axis when necessary

For charts with multiple series (metrics), Metabase adds a second y-axis on the right of the chart when the series are on very different scales, or when the series represent quantities that can't be compared by value (for example, price and quantity).

![A combo chart of orders per month as bars and average order total as a line. Without a split, the average runs low across the bars. With a split, the average gets its own axis on the right.](https://cdn.metabase.com/docs/c47a754161344e6a9f16af3920b6157654d2f5d47a6876eeffaa6a060ee6aa50/axes-split-y-axis.png)

Turn off **Split y-axis when necessary** to keep every series on one y-axis. You can also configure which axis (left or right) should be used by which series.

See [Use dual y-axes](#use-dual-y-axes) for working with split (dual) axes.

### Auto y-axis range

Metabase sets the lowest and highest values on the y-axis automatically based on your data. To configure ranges manually, turn off **Auto y-axis range** in axis settings, and set the **Min** and **Max** yourself. Keep in mind that setting min and max values manually can result in some data points being cut off from the chart.

![The same line chart of orders per month with an automatic y-axis range, a range from 300 to 600, and a range from 0 to 500 that cuts off the months above 500](https://cdn.metabase.com/docs/07d60f3ac47037f8473d1fc828752ed494d96f68fa2ebe13b949a5ca42c6fb38/axes-y-axis-range.png)

### Unpin from zero

On line charts and scatterplots, you can turn on **Unpin from zero** to start the y-axis closer to your lowest value instead, which can make small changes easier to see.

![The same scatterplot of products by price and average rating, colored by category. With Unpin from zero off, the dots sit in a band near the top of the chart. With it on, they spread out.](https://cdn.metabase.com/docs/12c907f98d7c5ee166e4514b7b5836bc5d6bcb6219546a1608c08349f647520a/axes-y-axis-unpin-from-zero.png)

**Unpin from zero** is only available for lines and scatterplots. If any series on the chart is displayed as bars or areas, Metabase hides the option, because bars and areas need to start at zero to show their size accurately. The option is also hidden when **Auto y-axis range** is off or the chart is [stacked](./series.md#stack-rows-bars-or-areas).

Scatterplots are unpinned from zero by default.

### Scale (y-axis)

How Metabase spaces values along the y-axis:

- **Linear**: Place values like on a number line, so the distance between two values matches the difference between them.
- **Power**: Place values by their square root, which spreads out small values and squeezes together large ones. It's a milder version of a log scale.
- **Log**: Space 1, 10, 100, and 1,000 evenly. Use a log scale when your values grow or shrink exponentially, or when they span very different orders of magnitude, so small values don't disappear next to large ones.

![The same line chart of values that grow by 1,000 each week, with the y-axis scale set to Linear, Power, and Log](https://cdn.metabase.com/docs/182e857ea536e6b44806234f1c422aba3c17f2fbb447e7344d4a2dbaea320c3b/axes-y-axis-scales.png)

Power and log scales work with zero and negative values. On a log scale, Metabase places values between -1 and 1 like on a linear scale.

### Show lines and tick marks (y-axis)

Choose **Show** or **Hide** for the value labels along the y-axis and the horizontal grid lines across the chart.

![The same bar chart with the y-axis lines and tick marks set to Show and Hide. Hide removes the y-axis values and gridlines.](https://cdn.metabase.com/docs/70c7ac29c59c55a658e19cd18efbd6f3af16777710d466d3b490e925bf971fd8/axes-y-axis-lines-and-tick-marks.png)

### Number of tick marks

How many intervals to split the y-axis into.

![The same area chart of the running total of accounts, with the y-axis from 0 to 2,000 and the number of tick marks left on auto, set to 1, and set to 4](https://cdn.metabase.com/docs/55b3a1005bbd67a5da7365b02071dc08c911de2d9fd66b8902f0869bb3dda663/axes-y-axis-number-of-tick-marks.png)

Each interval has a value and a grid line at its top and bottom, so the axis shows one more value than the number you enter. For example, on an axis from 0 to 2,000, set it to 4 to get five values: 0, 500, 1,000, 1,500, and 2,000. Leave the field empty to let Metabase choose.

Metabase treats the number as a target, not an exact count, so the axis might not show exactly the number of intervals you set. Metabase adjusts the intervals to keep the values on the axis round.

When the y-axis shows a [duration](./formatting.md#duration-formatting-options) on a **Linear** scale, Metabase places tick marks at round durations, like every 15 minutes or every 6 hours, so the axis can show fewer intervals than you set.

This option is hidden when **Show lines and tick marks** is set to **Hide**.

## Use dual y-axes

A chart with two or more series can show a second y-axis on the right, so that some series could use a different scale. You can let Metabase decide when to use dual axes, or add dual axes yourself.

![A combo chart of orders per month as bars and average order total as a line. Without a split, the average runs low across the bars. With a split, the average gets its own axis on the right.](https://cdn.metabase.com/docs/c47a754161344e6a9f16af3920b6157654d2f5d47a6876eeffaa6a060ee6aa50/axes-split-y-axis.png)

Metabase only splits axes automatically on charts with multiple metrics (like a Count and Average of Total). On a chart with one metric and a breakout, like Count by Category and Date, you can still [put a series on the right axis yourself](#choose-the-axis-for-each-series), but we don't recommend it: all the series measure the same thing, so putting one of them on a different scale makes the chart misleading. You can't split axes on stacked charts or on row charts.

Use dual axes with caution: viewers don't always notice that a chart has a second axis, and can interpret the chart as if all series were on the same scale.

### Let Metabase split axes automatically

When [**Split y-axis when necessary**](#split-y-axis-when-necessary) axes setting is on, which is the default, Metabase puts series on separate y-axes when:

- One series' range is 5% or less of the chart's total range, like order count next to total revenue, so without the dual axis, the series would look almost flat on a shared axis.
- The series have different [semantic types](../../../data-modeling/metadata/semantic-types.md), like a count of products and an average price, because things like count and price can't be compared on the same scale.
- The series' columns are formatted differently, like an average order total formatted as currency next to a plain count of orders. See [Formatting values](./formatting.md).

Metabase doesn't automatically split axes when the chart has only one metric, or when you turn on [Stack series](./series.md#put-each-series-in-its-own-panel), because each series gets its own panel and y-axis.

### Choose the axis for each series

To put a series on a specific axis (left or right), use the series setting on the **Data** tab in visualization settings. See [Choose Y-axis for the series](./series.md#choose-y-axis-for-the-series).

You can force Metabase to add a second axis even when **Split y-axis when necessary** is off, and none of the [conditions for automatic splitting](#let-metabase-split-axes-automatically) apply - just use the [series settings](./series.md#choose-y-axis-for-the-series) to put at least one series on the **Right** axis.

### Label both y-axes

When the chart has two y-axes, the **Axes** tab shows a **Left axis label** and a **Right axis label** instead of a single **Label**. See [Label (y-axis)](#label-y-axis).

## Axes on row charts

On [row charts](../line-bar-and-area-charts.md#row-charts), the bars run horizontally, so the axes trade places. The y-axis runs down the left side and lists the categories. The x-axis runs along the bottom and shows the values.

For the y-axis (categories), you can:

- Show or hide the label.
- Rename the axis.
- Show or hide the lines and marks.
- Use the **Ordinal** scale only, which gives each category its own row.

For the x-axis (values), you can:

- Show or hide the label.
- Rename the axis.
- Turn off **Auto x-axis range** to set the **Min** and **Max** values.
- Pick a **Linear**, **Power**, or **Log** scale.
- Show or hide the lines and marks.

Row charts don't have the options to split the value axis, unpin it from zero, set the number of tick marks, or compact or rotate the category labels.

## Further reading

- [Series and display settings](./series.md)
- [Goal lines](./goal-lines.md)
- [Formatting values on a chart](./formatting.md)
- [Line, bar, area, and row charts](../line-bar-and-area-charts.md)
- [Scatterplots and bubble charts](../scatterplot-or-bubble-chart.md)
