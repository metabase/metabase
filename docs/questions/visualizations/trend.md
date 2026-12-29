---
title: Trend
summary: Show a single number alongside how it compares to the previous period, a goal, or another column.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/trend
---

# Trend

![Trend settings](https://cdn.metabase.com/docs/4e5ed9c4b67bd21558faab6066493571984e193064afe567ddc94f09c456bd50/trend-settings.png)

The **Trend** visualization is great for displaying how a single number compares with:

- Previous time period(s).
- Custom values, like a target or goal.
- Values from another column.

To use this visualization, you'll need to have a single number grouped by a Time field, like the Count of Orders by Created At.

By default, the Trend chart will display the value of the number during the most recent period, as well as how much the number has increased or decreased compared to its value in the previous period. The period is determined by your group-by field; if you're grouping by Day, the Trend will show you the most recent day compared to the day before that.

By default, Trends will display increases as green (i.e., "good") and decreases as red ("bad"). If your number is something where an increase is bad and a decrease is good (such as Bounce Rate, or Costs), you can reverse this behavior in the visualization settings.

To format the number, like adding a currency symbol or changing the number of decimal places, go to the **Display** tab and click the three-dot menu (**...**). See [Formatting values on a chart](./visualization-settings/formatting.md).

## Adding comparisons

![Add comparison to a trend chart](https://cdn.metabase.com/docs/a973448e2889660a645679661dd24522353a858cd0efaa21373abf40ab9fe1c7/add-comparison.png)

To add a comparison, click on the **gear** icon in the lower left (next to Visualization). In the **Data** tab in the left sidebar, click **Add comparison**. You can select from:

- **Previous time period**
- **Previous value**. If there is no previous value, Metabase will ignore the value so the chart doesn't show a comparison with a null value.
- **Custom value**.
- **Value from another column**. Metabase will only show this option if your results contain multiple columns with aggregate values (e.g., if you have two Summarize columns).

You can add up to three comparisons.

## Further reading

- [Number charts](./numbers.md)
- [Gauge charts](./gauge.md)
- [Progress bars](./progress-bar.md)
- [Line, bar, area, and row charts](./line-bar-and-area-charts.md)
- [Offset](../query-builder/expressions/offset.md)
