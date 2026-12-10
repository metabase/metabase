---
title: Tooltips
summary: Control what people see when they hover over a data point, including values from multiple metrics.
redirect_from:
  - /docs/latest/questions/sharing/visualizations/tooltips
---

# Tooltips

When you hover over a data point on a chart in Metabase, you'll see a tooltip about that data.

![Tooltip](https://cdn.metabase.com/docs/2c8ad2da95aee297d876a1a98a7ae4358c07e142c30cbd856433521904995c60/tooltip.png)

## Customizing tooltips with multiple metrics

On line, bar, and area charts, you can display the values from multiple metrics either on the chart, or in the tooltips that Metabase adds to the data points on hover.

For example, if you have a question with two metrics (i.e., two summarizations - they don't have to be Metabase [metrics](../../data-modeling/semantic-layer/metrics.md)), like this question that has both the count and average of subtotal:

![Question with multiple summarizations](https://cdn.metabase.com/docs/61ae9d3600f833f5b31f27a351a6df4263c84fe0a9d4abbbea3283727c922218/multiple-metrics.png)

You can display the summarizations like so, with both the count and average on the chart.

![Count and average](https://cdn.metabase.com/docs/e42121b85ad78f9b5fa0aa32dd9c1283bb7ec1c2b380afc52a19762d86fcfe3f/count-and-average.png)

Or you could display one of the metrics on the chart, and include the other metric(s) in the tooltip. To do this, remove one of the metrics from the chart by going to the **Data** tab in the visualization settings and clicking the X on the metric(s) you want to remove.

Removing a metric will give you the option to add it as an additional metric to the tooltip. In the visualization settings, click on the **Display** tab, and add **Additional tooltip metrics**. Only metrics included in the summarization step of the question are available to add to the tooltip.

![Add additional tooltip metrics from the display tab. Only available when your chart has multiple metrics](https://cdn.metabase.com/docs/5306a651332cd471bcb1fed0100181449c2a3bd46caead0e97277666b61666d3/metrics-in-tooltip.png)

Here we've kept the count on the chart, but now when you hover over a bar on the chart, the tooltip also includes the relevant average.
