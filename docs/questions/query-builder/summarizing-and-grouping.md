---
title: Summarizing and grouping
summary: Summarize and group your data in Metabase's query builder to calculate metrics like counts, sums, and averages across different dimensions.
---

# Summarizing and grouping

![Summarizing](../images/summarize-step.png)

When we have a question like "how many people downloaded our app each day last week?", we're asking for a **summary** of the data. A summary is usually made up of two parts: one or more _numbers_ we care about (called a "metric" in data-speak), and how we want to see that number _grouped_ or _broken out_. To answer that example question of "How many people downloaded our app each day last week?"

- The metric would be the count of people who downloaded the app (the count of rows).
- We want that metric to be grouped by "each day."
- And we want to filter the rows for "last week."

There are two common ways you'll tend to summarize your data:

- Counting the number of rows in your table
- Getting the sum or average of a numeric column

And a lot of the time, you'll then **group** that metric by:

- Time
- Place
- Category

## Summary metrics

Adding a summarize step lets you choose how to aggregate the data from the previous step. You can pick one or more metrics, and optionally group those metrics by one or more dimensions (columns). When picking your metrics you can choose from basic functions like `sum`, `average`, and `count`; or you can pick a common metric defined by an admin; or you can create a [custom expression](./expressions.md) by writing a formula.

Basic metrics include:

- **Count of rows:** the total number of rows in the table, after any filters have been applied. If you're looking at your `Orders` table and want to know how many orders were placed with a price greater than \$40, you’d filter by “Price greater than 40,” and then select `Count of rows`, because you want Metabase to count how many orders matched your filter.
- **Sum of …:** the sum of all the values in a specific column.
- **Average of …:** the average of all the values in a single column.
- **Number of distinct values of…:** the number of unique values in all the cells of a single column. This is useful when trying to find out things like how many different _types_ of products were sold last month (not how many were sold in total).
- **Cumulative sum of…:** This gives you a running total for a specific column. In order for this metric to be useful you'll need to group it by a date column to see it across time.
- **Cumulative count of rows:** This gives you a running total of the number of rows in the table over time. Just like `Cumulative sum of…`, you'll need to group this by a date column in order for it to be useful.
- **Standard deviation of …:** A number which expresses how much the values of a column vary, plus or minus, from the average value of that column.
- **Minimum of …:** The minimum value present in the selected field.
- **Maximum of …:** The maximum value present in the selected field.

If you summarize and add a grouping you can then summarize _again_. You can also add steps to filter and/or join in between. For example, your first summarization step could be to get the count of orders per month, and you could then add a second summarization step to get the average monthly order total by selecting the `Average of…` your `count` column.

![Multiple summarize steps](../images/multiple-summarize-steps.png)

You can also add metrics and groupings on the results page in the summarize sidebar. The **Summarize by** box is where you pick the number ("metric") you want to see, and the **Group by** box is where you pick how to group that number (or how to "break it out"). To add a metric or a grouping, type its name in the box and select it, or drag it from the list of fields next to the boxes. Each metric and grouping shows up in its box as a chip:

- To change how a metric on a column is calculated, like a sum to an average, click the arrow on its chip.
- To remove a metric or a grouping, click the **X** on its chip.
- To remove all metrics and groupings, click **Clear all**.

To write a metric or a grouping as a [custom expression](./expressions.md), type `=` in the box, or select **Custom aggregation** in **Summarize by** or **Custom column** in **Group by**. Then write the formula in the formula bar, and click **Add**.

If you add a grouping without a metric, Metabase adds **Count of rows** to **Summarize by**.

If your admins have created any named [metrics](../../data-modeling/semantic-layer/metrics.md) or [measures](../../data-modeling/semantic-layer/measures.md) that are specific to your company or organization, they will be in the **Summarize by** dropdown under the **Metrics** or **Measures** section. These might be things like your company’s official way of calculating revenue.

By default, Metabase will limit the number of aggregated rows displayed to 10,000 rows. You can change this limit with the environment variable [`MB_AGGREGATED_QUERY_ROW_LIMIT`](../../configuring-metabase/environment-variables.md#mb_aggregated_query_row_limit).

## Grouping your metrics

Depending on the grouping column you select, Metabase will show you what it thinks is the best default visualization or chart for this summary. So if you select a date column, you'll see a line chart like this (you can click the green **Summarize** button to view the summarize sidebar).

![Grouping by a date column](../images/summarize-timeseries.png)

When you click a column in the list of fields, it replaces any groupings in **Group by**. To _add_ a grouping, drag the column to **Group by**, type its name in **Group by**, or Alt + click the column (Option + click on a Mac). To remove a grouping, click the **X** on its chip.

![Multiple groupings](../images/summarize-timeseries-breakout.png)

Some grouping columns will give you the option of choosing how big or small to make the groupings:

- For datetime columns, you can click the time unit on the chip, like **Month** in **Created At: Month**, to change the grouping to day, week, hour, quarter, year, etc. You'll also be able to add multiple breakouts by the same datetime column with different time granularities (for example, group by week and day of the week). For information on grouping by week of year, see [Week of year](./expressions/week.md).
- For numeric columns like age, Metabase will automatically "bin" the results, so you'll see your metric grouped in age brackets, like 0–10, 11–20, 21–30, etc. Just like with dates, you can click on the current binning option to change it to a specific number of bins. Currently, you can't choose your own ranges for bins.

Automatic binning splits the range of values into about 8 bins. On self-hosted Metabases, admins can change that number with the [`MB_BREAKOUT_BINS_NUM`](../../configuring-metabase/environment-variables.md#mb_breakout_bins_num) environment variable.

![Binning options](../images/histogram-bins.png)

If you select a fixed number of bins, Metabase will break the range of the data into that number of equal size intervals. Some intervals might end up having no data, and Metabase will not display them.

- For latitude and longitude columns, Metabase bins the results automatically, using bins that are 10 degrees wide. Click the binning option to bin by a set number of degrees, or to turn binning off.

On self-hosted Metabases, admins can change the default bin width with the [`MB_BREAKOUT_BIN_WIDTH`](../../configuring-metabase/environment-variables.md#mb_breakout_bin_width) environment variable.

## Pivot your groupings into rows and columns

To show your summary as a [pivot table](../visualizations/pivot-table.md), click the **Pivot into rows and columns** icon next to **Group by** in the summarize sidebar. The boxes change to **Values**, **Columns**, and **Rows**, and your groupings move to **Columns**. Once **Rows** has a grouping and **Values** has a metric, Metabase shows the results as a pivot table.

You can also start a pivot without the icon: drag a column below the boxes, and drop it on **Create pivot**, which appears while you drag. The column goes in **Rows**.

To go back, click the icon again (**Back to breakouts**). The groupings in **Rows** move back to **Group by**, and Metabase picks a chart for the results again.

The pivot icon shows only when your database supports pivot tables, and the summary is the last step of the question.
