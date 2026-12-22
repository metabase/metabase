---
title: "Explore dashboards"
summary: "How to see, download, and explore the data behind dashboards and questions in Metabase"
---

# Explore dashboards

> Prefer to learn with an AI agent? Check out the [Learn Metabase Claude skill](https://www.metabase.com/learn/cheat-sheets/claude-skill-learn-metabase).

This tutorial will walk you through exploring questions and dashboards in the Examples collection included with every fresh Metabase installation.

You can find the Examples collection in the left navigation sidebar. If you need a refresher, check out the previous article on [how to find data in Metabase](./find-data.md).

We'll work with the **E-commerce Insights** dashboard pinned in the Examples collection.

## See and download results as a table

You can see and download the numbers behind every dashboard and chart.

1. **Go to the E-commerce Insights dashboard in the Examples collection.**

   You should see multiple tabs and cards with charts. For example, the **“Revenue and orders over time”** card shows the total revenue and order count for each month. The data shows an interesting seasonal pattern for orders, so let’s explore it further!

2. **Open the question “Revenue and orders over time”** by clicking on the chart title in the dashboard.

   From the question view, you can add summaries and filters, but first, let’s look at the raw results behind the question.

3. **See the results as a table** by clicking on the table icon under the chart.

   Each row represents a month, and there are two columns: one for total revenue and one for order count, corresponding to the two series that were displayed on the chart.

   ![Table view](https://cdn.metabase.com/docs/9e8ad1d1ade55f86ccd59b8af3d2c6a45d8b8823a4aa8670049c0a3f7d36f683/table-view.png?w=1462&h=1216)

   You can switch back to visualization by clicking on the chart icon next to the table icon.

4. **Download results** by clicking on the arrow in the cloud icon in the bottom right of the screen.

   You can download the results as a spreadsheet or other formats.

Learn more about [table visualizations](../questions/visualizations/table.md) and [exporting data](../questions/exporting-results.md).

## Change the visualization type

You can change a question's visualization without having to worry about changing the question's settings for other people (though you can overwrite a question if you need to).

For example, you can switch between showing time series as a bar chart or a line chart, or maybe you just really hate pie charts (not us – we love all our charts equally). And our pies are technically donuts.

Let's make “Revenue and orders over time” into a line chart.

1. **Open the question “Revenue and orders over time”** from the "Examples" collection.

2. **Open the visualization sidebar** by clicking on the "Visualization" icon in the bottom left of the chart.

   You'll see that this is currently a **Combo** chart: it combines bars and lines.

3. **Switch to a line chart** by clicking on "Line".

   Now both series – total orders per month and total revenue per month – will be represented by lines (notice the two axes):

   ![Revenue and orders as a line chart](https://cdn.metabase.com/docs/e07c7b6f00ec796ef0ebf78413e03b951787687b7284f50d04deabf7a7dedd68/line-chart.png?w=2284&h=1226)

## Drill down on records

On many charts in Metabase, you can get more information about any value on a chart simply by clicking on the data point that you're interested in.

1. **Open the E-commerce Insights dashboard and switch to the “Portfolio Performance” tab**.

   The **“Revenue by state”** chart shows the map of the United States and revenue for each state. Texas has the largest revenue (look for the region with the darkest color).

   Why is Texas so successful? We can dive deeper into the Texas numbers and look at the orders that contribute to the revenue.

2. **Look at all orders from Texas** on the “Revenue by state” chart:

   - Click on Texas (the region with the darkest color)
   - Select “See these Orders” from the menu.

   You’ll see a table that shows all orders from Texans. From here, you could look for patterns in activity. For example, are there specific products that sell more? Are there times of day or days of the week that have spikes in activity?

   You can continue drilling down into the data from this table view.

   Let’s look for all Texas orders _for a specific product._

3. **Find all records for a product with ID `1`**:

   - Click on a cell in the Product ID column that contains ID 1. You will summon the action menu.
   - In the action menu, select "View this Product's Orders".

   The table will now display just the orders from Texas for this specific product. You can see the exact filters applied to the data above the table:

   ![Filter for orders from Texas, shown above the table](https://cdn.metabase.com/docs/5bf44add3b488ca834f10256362befb38ff8c8532b2ebb08de63912371f7b9e5/filters-drill-down.png?w=662&h=440)

   You could continue drilling through this data. For example, you could click on any user ID, and see just the orders for that user and that product. You can go all the way down to individual unaggregated records.

4. **Return to the original “Revenue by state” question** by clicking on “Started from Revenue by state” at the top left of your screen.

The drill-through options that you get depend on the type of chart you're using and your data: for example, on time series charts you can select a time period to zoom in on it.

## Summary

You can explore data behind dashboards and questions on your own. For example, you can:

- See and download results as a table.
- Change the visualization type.
- [Drill down on metrics](../questions/visualizations/drill-through.md) to see individual records.

In the next tutorial, you'll learn how to ask more complicated questions about this data, like "What were the most popular products in Texas in June 2024?".
