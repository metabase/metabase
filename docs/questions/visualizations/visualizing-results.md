---
title: Visualization overview
summary: Pick the right chart for your results and customize how it looks.
redirect_from:
  - /docs/latest/users-guide/05-visualizing-results
  - /docs/latest/questions/sharing/visualizing-results
  - /docs/latest/questions/visualizations
---

# Visualization overview

While tables are useful for looking up information or finding specific numbers, it's usually easier to see trends and make sense of data using charts.

## Visualize query results

The query builder will automatically select an appropriate chart to visualize your results. With native queries, however, you'll need to manually select a chart type.

### Visualizing questions in the query builder

To visualize results of a question built in the [query builder](../query-builder/editor.md), click on the **Visualize** button under the last query builder step. Metabase will select a chart type most appropriate for your data, but you can [change the visualization type](#change-visualization-type). You can also toggle between the visualization and the table of results.

You can switch between the visualization view and the query builder using the **Visualization**/**Editor** button in the top right.

![Switch to editor](https://cdn.metabase.com/docs/504825859cf7b53c379a76afcdb1ec32e45edb5fbe14c1a42c60d5c1176e8320/switch-to-editor.png)

### Visualizing native questions

To visualize results of a native query, click on the **Visualization** button in the bottom of the screen and select a visualization type.

![Visualize a native query](https://cdn.metabase.com/docs/97bf09fdbb6b44d50ef5ab707ecf52e433b1e7efc1ab6e625fa238d485c0f2a3/visualize-native.png)

As long as the shape of the native query results is appropriate for the chart type - for example, a metric grouped by a date column for a trend chart - you'll be able to use all chart types, except [pivot tables](./pivot-table.md). [Pivot tables](./pivot-table.md) are currently unavailable for native queries.

## Change visualization type

To change how the answer to your question is displayed, click on the **Visualization** button in the bottom-left of the screen to open the visualization sidebar.

![Visualization options](https://cdn.metabase.com/docs/76c3543f5e6e47bd7d61ef70454b4936084168a689128e50ab47bf04987c3ffa/VisualizeChoices.png)

If a particular visualization doesn't make sense for your answer, that option will appear in the "More charts" section. You can still select one of these other charts, though you might need to fiddle with the chart options to make the chart work with your data.

Not sure which visualization type to use? Check out [Which chart should you use?](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/visualization/chart-guide)

## Visualization options

![Options for a chart](https://cdn.metabase.com/docs/75c9b9073eebd4f20b74462049d7f0a62b945f99449159d0b54fe9f65341b601/viz-options.png)

Each visualization type has its own advanced options. To change the settings for a specific chart, for example a row chart, click on the **Gear** button in the bottom left.

## Questions and dashboard cards have separate visualization settings

For questions that are also displayed on dashboards, Metabase stores visualization settings in two places:

- **Question settings**: the settings that you save with the question. When you add the question to a dashboard, the dashboard card starts with these settings.
- **Dashboard card settings**: the settings that you change on a card in dashboard edit mode. These settings only apply to that card. The question, and other cards that show the same question, don't change.

A dashboard card shows the question's settings, except for each setting that you or someone else changed on the card. So if you change a setting on the question, the card  will only shows the change if the same setting hasn't already been configured on the dashboard level. See [Changing a card's visualization settings](../../dashboards/introduction.md#changing-a-cards-visualization-settings) and [Changes to a question don't show up on a dashboard card](../../troubleshooting-guide/visualization.md#changes-to-a-question-dont-show-up-on-a-dashboard-card).

## Area charts

[Area charts](./line-bar-and-area-charts.md) are useful when comparing the proportions of two metrics over time. Both bar and area charts can be [stacked](./visualization-settings/series.md#stack-rows-bars-or-areas).

![Stacked area chart](https://cdn.metabase.com/docs/68285fc86a09537a72d8c24bb5edfc16ca49639a99c2f4651be66ebcd374e031/area.png)

## Bar charts

[Bar charts](./line-bar-and-area-charts.md) are great for displaying a number grouped by a category (e.g., the number of users you have by country).

![Bar chart](https://cdn.metabase.com/docs/77d69ed763b97a37d4c9cee6c8795a7919167746ffacde962a976a988e60139a/bar.png)

## Box plots

[Box plots](./box-plot.md) show the distribution of numeric data, displaying the median, quartiles, and outliers for each group.

![Box plot](https://cdn.metabase.com/docs/085a3cacdc43a4159d8dfa6df55ece337fc8dfde7f1867dcf46d29a46484637a/box-plot.png)

## Combo charts

[Combo charts](./line-bar-and-area-charts.md#combo-charts) let you combine bars and lines (or areas) on the same chart.

![Line + bar](https://cdn.metabase.com/docs/2961f1c52bc3f1f3ffe6f5940f6b90251767e3b88d8eebc65565fb30bc579853/combo-chart.png)

## Detail

The [Detail](./detail.md) visualization shows a single result record (row) in an easy-to-read, two-column display.

![Detail of a record in the account table](https://cdn.metabase.com/docs/92a5a9dad2372d0b78085f502d4a233ff4b5293ba95417766fa0ee31d52c0291/detail.png)

## Funnel charts

[Funnels](./funnel.md) are commonly used in e-commerce or sales to visualize how many customers are present within each step of a checkout flow or sales cycle. At their most general, funnels show you values broken out by steps, and the percent decrease between each successive step.

![Funnel](https://cdn.metabase.com/docs/11bada4602bbdda379889c17d2cb0122d1c37906026c51c7817294cce741bbc8/funnel.png)

## Gauges

[Gauges](./gauge.md) allow you to show a single number in the context of a set of colored ranges that you can specify.

![Gauge](https://cdn.metabase.com/docs/90e75a26515bce387bb44dd4c843849bb2986e0e07b80dc9acc7f44fa9a43adb/gauge.png)

## Line charts

[Line charts](./line-bar-and-area-charts.md) are best for displaying the trend of a number over time, especially when you have lots of x-axis values. For more, check out our [Time series analysis](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/time-series) tutorial.

![Trend lines](https://cdn.metabase.com/docs/7c3dd78f0b16c36d548d21de3e58be931715012d4b75f86edd747daf43651a7b/trend-lines.png)

## Maps

When you select the [Map](./map.md) visualization, Metabase will automatically try and pick the best kind of map to use based on the table or result set.

![Region map](https://cdn.metabase.com/docs/61ce0a062f2e9a0158b86952eaf6e52c5401a03855682dcb353beb888b2cccf1/map.png)

## Numbers

The [Numbers](./numbers.md) option is for displaying a single number, nice and big.

![Number](https://cdn.metabase.com/docs/52b9c924d53ef4830250d323d6ad1698fd4112c5eaf968bf9f3001cef21e0547/number.png)

## Pie, donut, and sunburst charts

A [pie chart or donut chart](./pie-or-donut-chart.md) can be used when breaking out a metric by a single dimension, especially when the number of possible breakouts is small, like accounts by plan.

A [sunburst chart](./pie-or-donut-chart.md) is a pie chart with more than one ring to show the data broken out by additional dimensions.

![Donut](https://cdn.metabase.com/docs/d5b36155747584e3dfbd78d618e6a0a196200f436f00429cae3348aa8e8cb54a/pie-sunburst-demo.png)

## Pivot tables

[Pivot tables](./pivot-table.md) allow you to swap rows and columns, group data, and include subtotals in your table. You can group one or more metrics by one or more dimensions.

![Pivot table options](https://cdn.metabase.com/docs/951888f0b7943e3f66a6aeaa87ba92219e50befb703d6bd901d66230c2b5b95d/pivot-table-options.png)

## Treemaps

[Treemaps](./treemap.md) display hierarchical data as nested rectangles, sized by a metric. Use them to break a total down across one or two nested categorical dimensions.

![Treemap](https://cdn.metabase.com/docs/c2a9fd59b0409a0d788884c1535ce1defe90d57b97d433c77e53e411a094b752/treemap.png)

## Progress bars

[Progress bars](./progress-bar.md) are for comparing a single number to a goal value that you set.

![Progress bar](https://cdn.metabase.com/docs/2169ce180810e27c481b56f1083581adc6b80ef0d71560116cbbd3b1666302aa/progress.png)

## Row charts

[Row charts](./line-bar-and-area-charts.md#row-charts) are good for visualizing data grouped by a column that has a lot of possible values, like a Vendor or Product Title field.

![Row chart](https://cdn.metabase.com/docs/6abe810b3520c0e95f2bebfa1f4dd71de4d0c85b27a73236c61fd07b72626d1a/row.png)

## Tables

The [Table](./table.md) option is good for looking at tabular data (duh), or for lists of things like users or orders.

![Conditional formatting](https://cdn.metabase.com/docs/e7e45487b99045a0c3199c632d9bd0427c83d9716c15de4f9a4524654e249a60/conditional-formatting.png)

## Trends

The [Trend](./trend.md) visualization is great for displaying how a single number has changed between two time periods.

![Trend settings](https://cdn.metabase.com/docs/4e5ed9c4b67bd21558faab6066493571984e193064afe567ddc94f09c456bd50/trend-settings.png)

## Histograms

If you have a bar chart like Count of Users by Age, where the x-axis is a number, you'll get a special kind of bar chart called a [histogram](./line-bar-and-area-charts.md#histograms) where each bar represents a range of values (called a "bin").

![Histogram](https://cdn.metabase.com/docs/47263a46303685db6b76e6d4ab01ce87629a60819d3c815fd9b2839328bbba24/histogram.png)

## Sankey charts

[Sankey charts](./sankey.md) show how data flows through multi-dimensional steps.

![Left-aligned sankey chart](https://cdn.metabase.com/docs/6f7e613f5f2c9dc5609c5ed7aa8668e340fdecc0b71360aa56264028c5e4c25e/sankey-left-aligned.png)

## Waterfall charts

[Waterfall charts](./waterfall-chart.md) are a kind of bar chart useful for visualizing results that contain both positive and negative values.

![Waterfall chart](https://cdn.metabase.com/docs/4511e2b1f64b21eca30a87baa9420a15dacff18de342682c892f3879765f350a/waterfall-chart.png)

## Scatterplots and bubble charts

[Scatterplots](./scatterplot-or-bubble-chart.md) are useful for visualizing the correlation between two variables, like comparing the age of your people using your app vs. how many dollars they've spent on your products.

![Scatter](https://cdn.metabase.com/docs/6ee228a6ba404575d7ac0c4713b2b2d15465ee9e4a770f02406d8888a682e222/scatter.png)

## Custom visualizations

On [Pro and Enterprise plans](https://www.metabase.com/pricing), admins can add [custom visualizations](./custom.md): chart types you build with the Custom Visualizations SDK and upload to Metabase. Once a custom visualization is installed, it shows up in the visualization picker alongside the built-in charts.

## Styling and formatting data in charts

![Chart formatting options](https://cdn.metabase.com/docs/3a9b7e440eebf966a4f690972c09830cae1327c5cb8c2f6d387d3c569c1d2e99/chart-formatting-options.png)

You can access formatting options for the columns used in a chart. Just open the visualization settings by clicking on the **Gear** icon in bottom left.

Options differ depending on the chart, and can include settings for the chart's data, its display, and its axes. Many charts share the same settings:

- [Formatting values on a chart](./visualization-settings/formatting.md)
- [Chart axes](./visualization-settings/axes.md)
- [Chart legends](./visualization-settings/legend.md)
- [Series and display settings](./visualization-settings/series.md)
- [Goal lines](./visualization-settings/goal-lines.md)
- [Trend lines](./visualization-settings/trend-lines.md)
- [Tooltips](./visualization-settings/tooltips.md)

See also [Formatting defaults](../../data-modeling/metadata/formatting.md).

## Further reading

- [Charts with multiple series](../../dashboards/multiple-series.md)
- [Custom visualizations](./custom.md)
- [Appearance](../../configuring-metabase/appearance.md)
- [BI dashboard best practices](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/dashboards/bi-dashboard-best-practices)
