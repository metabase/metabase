---
title: Metrics explorer
summary: Explore metrics and measures across dimensions and compare them side by side.
---

# Metrics explorer

The metrics explorer is a space for ad-hoc analysis of [metrics](../data-modeling/semantic-layer/metrics.md) and [measures](../data-modeling/semantic-layer/measures.md)

![Metrics explorer](https://cdn.metabase.com/docs/2acfc665d62da088e6728fec88cb7715008a4bfc03514860268b805f1084cdef/metrics-explorer.png)

The metrics explorer can help you visualize trends and breakdowns of different metrics and measures from one or more data sources. For example, you might want to see how the revenue trend compares to changes in customer sentiment for different products.

You can:

- [Explore metrics and measures along their dimensions](#explore-a-metric-or-a-measure)
- [Compare multiple metrics and measures](#compare-metrics-and-measures)
- [Do math with metrics](#calculations-with-metrics-and-measures)
- [Break out by additional dimensions](#break-out-by-dimensions)
- [Filter each metric or measure](#filter-metrics-and-measures)
- Zoom into time periods

The metric explorer is intended for ad hoc exploration and analysis. Currently, you can't save the results of your explorations. You can use the [query builder](../questions/query-builder/editor.md) to create saved explorations.

To share your metric explorations with people in your organization, you can copy the link (which will look like `[your-metabase-URL]/explore#abunchofcharacters`). The link encodes your explorations, so other people will be able to see what you see.

## Explore a metric or a measure

In the metrics explorer, you can explore how a measure or metric varies across dimensions.

To open a **metric** in the Metrics Explorer:

1. Navigate to the metric's home page.

   To get to the metric's home page, you can click on a metric from its collection, from the [metrics browser](../data-modeling/semantic-layer/metrics.md#see-all-metrics), or from search.

2. To view the metric in the explorer, click **Explore** in the top right corner.

To return to the metric's home page, click the metric card in the search bar and select **Go to metric home page**.

To open a **measure** in the metrics explorer:

1. Navigate to the measure in **Data Studio > Connected data > [Your table] > Measures**.
2. Select your measure.
3. On the measure's page, click **three dots** next to the measure's name and select **Explore**.

When you open a measure or metric in the Metrics explorer, Metabase plots it along the most appropriate dimension. To change how the metric is broken out, click the current breakout dimension in the bottom controls to open the **Break out** sidebar. 

The sidebar lists the metric's or measure's [dimensions](../data-modeling/semantic-layer/metrics.md#metric-dimensions), excluding primary key and foreign key dimensions. The heading reads **Dimensions** when you select a single metric or measure, or **Shared dimensions** when you [compare](#compare-metrics-and-measures) multiple metrics or measures. 

To see the total result without any dimensions, select **No breakout**.

You can also [break out](#break-out-by-dimensions) a metric/measure by additional dimensions or [filter the metric/measure](#filter-metrics-and-measures).

Column labels are hidden from the visualization by default. To show them, open the **...** menu in the bottom controls and enable the **Show column labels** toggle.

### Time and country dimensions

Metabase collapses all time columns into a single **Time** bucket and all country columns into a single **Country** bucket. 

- A column appears in the **Time** bucket based on its data type, so any date or datetime column is included. 
- A column appears in the **Country** bucket based on its semantic type, so the **Country** bucket only appears when a column has the **Country** semantic type. 

To break out by a specific time or country column, click the slider button next to **Time** or **Country** and choose one.

![Metrics explorer time bucket](https://cdn.metabase.com/docs/826c9f521311951960c442a53d85cfa49ace486e7adead1556e4fd806db1634d/metrics-explorer-time-bucket.png)

## Compare metrics and measures

To compare multiple metrics or measures:

1. [Open one of the metrics/measures in the metrics explorer](#explore-a-metric-or-a-measure).
2. Click the top search bar and search for another measure or metric you want to add.

3. Press **Enter** or click **Run** in the search bar.

   ![Compare metrics](https://cdn.metabase.com/docs/d451d517c779ad1c364b775ff70d95ae803afa04327a699abfa1643f087ffffb/compare-metrics.png)

You can add the same metric/measure multiple times. This is useful if you want to [break out](#break-out-by-dimensions) or [filter](#filter-metrics-and-measures) the metric, while keeping the total trend visible. For example, you might want to compare the trend of total revenue to the revenue of a single product category.

Once you pick the metrics or measures, open the **Break out** sidebar to choose a dimension to compare them by. Metabase matches dimensions across metrics/measures differently depending on the column type:

- **Compare across different time or country columns.** If your metrics/measures have time or country dimensions, you can choose which column each metric/measure uses for the comparison, even if they're different columns. For example, you can compare Orders by their order date with Reviews by their review date. Click the slider icon next to **Time** or **Country** to choose a dimension for each metric/measure.
  ![Metrics explorer time bucket comparison](https://cdn.metabase.com/docs/1474a1a4d2f9c8bc090b576434e0b36b39afb8647f6ed47b753941a3192f1ebc/metrics-explorer-time-bucket-comparison.png)
- **Other columns require an exact match.** The column appears as a comparison option under **Shared dimensions** only if both metrics/measures have it. To break out by a dimension that only one metric/measure has, click **See all** and select it.

![Compare metrics](https://cdn.metabase.com/docs/2447facf540c8dda48d84a7682af904911a910f6fc251a9aaf2ab81f3d907582/two-metrics.png)

Metabase treats dimensions as shared when the metrics or measures come from the same data source, or when their data sources have foreign key relationships to a common data source.

You can [filter](#filter-metrics-and-measures) or [break out](#break-out-by-dimensions) each metric/measure separately, or [do simple calculations with metrics/measures](#calculations-with-metrics-and-measures).

## Break out by dimensions

You can also break out each metric by additional dimensions. For example, you might want to compare overall revenue to the number of orders for each product category.

![Break out](https://cdn.metabase.com/docs/2856506d82b63417dd1f31231ce30dbbedb817a9615f650ed6b59c5972ba9a8c/breakout-chart-explorer.png)

To break out a metric or measure by additional dimensions:

1. Click the metric's card in the search bar.
2. Select **Add a series breakout**
   ![Break out by](https://cdn.metabase.com/docs/07b835e4175f8358227bb062805d3fdac740e670cf07684d48b4309ea31068d4/break-out-metric.png)
3. Choose the breakout dimension.

To remove the breakout, click on the measure/metric card in the search bar again and select **Remove series breakout**.

## Filter metrics and measures

You can add filters to each metric/measure in the metrics explorer. For example, you might want to compare overall revenue trend to number of orders for one specific product category.

To add a filter to a metric or measure:

1. Click the **filter** icon in the top right corner of the metrics explorer.
2. Select the metric/measure you want to filter.
3. Select the field to filter and define the filter.

You'll see the filter added below the metric or measure's card in the search bar. To remove the filter, click the **X** on the filter's card.

![Filtered metric](https://cdn.metabase.com/docs/302858fc4701bc721758860250a703a2f0e991279b161fe36c3942a5fa27994c/filtered-metric.png)

## Calculations with metrics and measures

You can use the four basic math operations (`+`,`-`,`*`,`/`) on metrics/measures in the metrics explorer. For example, you can explore how revenue per user, `Revenue / Active users`, changes with time.

The metrics explorer is especially useful when metrics and measures are associated with different data sources, like if you have a  "Revenue" metric on the `Subscriptions` table and an "Active users" metric on the `Events` table. If you were to compare these metrics in the query builder, you'd have to wrangle their tables with joins, but the metrics explorer lets you compare these metrics by just typing out a formula.

![Math with metrics](https://cdn.metabase.com/docs/189c4da6b40ce11c03bbaa462b246062bfa1c806fed49eaced2ebbe0cf796e38/math-with-metrics.png)

To write an expression with metrics/measures, just start entering the formula into the search bar. You can use `+`,`-`,`*`,`/`, parentheses, numbers, or other metrics (including using the same metric multiple times). To visualize the results, just press Enter.

To edit the expression, click on the expression's card in the search bar and click **Edit**.

You can also rename your expressions. For example, you might want to rename your formula `Revenue / Active users` as `Per user revenue`. To rename the expression, click the expression's card in the search bar, click **Rename**, and type the new name.

## Further reading

- [Metrics](../data-modeling/semantic-layer/metrics.md)
- [Measures](../data-modeling/semantic-layer/measures.md)
- [Summarizing and grouping](./query-builder/summarizing-and-grouping.md)
- [Visualization overview](./visualizations/visualizing-results.md)
