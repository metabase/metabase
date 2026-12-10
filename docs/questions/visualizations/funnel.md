---
title: Funnel charts
redirect_from:
  - /docs/latest/questions/sharing/visualizations/funnel
description: Funnel charts visualize how a value is broken out by a series of steps, and the percent change between steps. To build a funnel chart in Metabase, you need a table with the name and value for each step.
---

# Funnel charts

Funnel charts visualize how a value is broken out by a series of steps, and the percent change between steps.

![Funnel](https://cdn.metabase.com/docs/11bada4602bbdda379889c17d2cb0122d1c37906026c51c7817294cce741bbc8/funnel.png)

Funnels are commonly used in e-commerce or sales to visualize how many customers are present within each step of a checkout flow or sales cycle. Funnels only make sense if the steps are sequential, with the metric dropping from one step to the next.

## Data shape for a funnel chart

To create a funnel in Metabase, you'll need to have a table with at least two columns: one column that contains the funnel's steps, and another column that contains the metric you're interested in, like the number of customers at this step.

Here's the data shape used to create the chart above:

| Stage         | Opportunities |
| ------------- | ------------- |
| Leads         | 3901          |
| Qualification | 3714          |
| Prospecting   | 3231          |
| Proposal      | 2972          |
| Negotiation   | 1588          |
| Closed        | 737           |

If you have more columns in your query results, you can select which columns should be used for the funnel steps and the metric in the [data settings](#funnel-chart-settings).

By default, Metabase will present steps in the same order as they appear in the query result, but you can reorder or hide the steps in the [data settings](#funnel-chart-settings).

## Build a query for a funnel chart

To create a query with a result that has the shape required for a funnel chart, you'll probably need to summarize your data.

If your (original, unaggregated) data already contains a field with the step for every data point, you can build a simple query with a breakout by steps:

![A query in the query builder used to build a funnel chart](https://cdn.metabase.com/docs/96010ca5bfaac19fb7829366b9e942d251eab431a5f2eef69ebcfe71a694957d/build-a-funnel-query.png)

If data for the different steps of the funnel comes from different tables, or if you need to use different filters or aggregation rules for each step, you can create separate questions for each step, and then combine them with a SQL query.

For example: you could create three separate [query builder](../query-builder/editor.md) questions, each returning the counts for `Leads`, `Qualification`, and `Proposal` stage. Then you'd write a [SQL query](../native-editor/writing-sql.md) that [references those questions](../native-editor/referencing-saved-questions-in-queries.md) and uses `UNION` to return results in the right shape to build a funnel chart.

```sql
-- example of a query that retrieves results of questions and combines them with UNION

SELECT 'Leads' as step, * from {% raw %}{{#120-leads}}{% endraw %}
UNION
SELECT 'Qualified' as step, * from {% raw %}{{#121-qualified}}{% endraw %}
UNION
SELECT 'Prospects' as step, * from {% raw %}{{#122-prospects}}{% endraw %}

```

![Data for the funnel coming from a SQL union](https://cdn.metabase.com/docs/246ebf586340e086c4e1ea7407ade82c3f1bb030c93d3063ace93e6fe6ee18ad/funnel-as-sql.png)

## Combine number questions into a funnel on a dashboard

If you already have a separate question for each step, and each question returns a single number, you can combine those questions into a funnel on a dashboard card. You don't need to write SQL.

1. **Add a number question to a dashboard.** Add the question for the first step of your funnel. The question should be displayed as a number or a gauge.

2. **Visualize the card as a funnel.** In dashboard edit mode, hover over the card and click **Visualize another way**. Metabase changes the visualization to a funnel chart with one step.

3. **Add the other steps.** In the **Manage data** sidebar, click **Add more data**, then add the other questions that return a single number. Each question becomes a step in the funnel, and Metabase uses the question's name as the step's name.

4. **Reorder the steps.** Drag the step names below the chart to put the steps in the right order.

5. **Save** your changes.

You can also combine number questions into a bar chart. See [Combining number charts](../../dashboards/multiple-series.md#combining-number-charts).

## How to read a funnel chart

Funnel charts show the value of the metric for each step, and how the metric compares to the value at the _first_ step. The first step's metric is displayed to the left of the chart.

![Funnel chart with a tooltip](https://cdn.metabase.com/docs/7c98ec28d747021b76746202130b4c8245bbb4634981061c344981eb4fd4a8cf/read-a-funnel.png)

So for example, "76.19%, 2,972" under a step means that the value of the metric at this step is 2,972, which is 76.19% of the value of the _first_ step (equal to 3,901).

To see percentage comparison with the _previous_ step (instead of the first), hover over the step and read the tooltip.

## Funnel chart settings

To open chart settings, click on the **Gear** icon in the bottom left.

![Funnel chart settings](https://cdn.metabase.com/docs/4cd63322db113fff929aff47f3bc4107147957c05ddc31dca41017b1c00650ce/funnel-settings.png)

If you have more than two columns in your query results, you can select which columns should be used for the funnel steps and the measure in the **Data** tab.

You can reorder funnel steps by dragging and dropping, or hide a step by clicking on the **Eye** icon on the step card.

To edit the [formatting](./visualization-settings/formatting.md) of the metric, click on **Three dots** next to the metric. The formatting will only apply to the _metric itself_, but _not_ to the percentage values that compare each step's metric to the first step. See [Metabase doesn't format the percentages it calculates](./visualization-settings/formatting.md#metabase-doesnt-format-the-percentages-it-calculates).

## Limitations and alternatives

Currently, you can't change the color or orientation of the funnel, or add breakouts. Consider using a [bar or row chart](./line-bar-and-area-charts.md) for more flexible visualization options.
