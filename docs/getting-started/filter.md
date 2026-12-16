---
title: "Filter and limit data"
summary: "Learn all the ways to filter and limit data in Metabase"
---

# Filter and limit data

> Prefer to learn with an AI agent? Check out the [Learn Metabase Claude skill](https://www.metabase.com/learn/cheat-sheets/claude-skill-learn-metabase).

{% include youtube.html id='wvtvtQGHr_s' %}

## Introduction

In Metabase, you can restrict the data you're seeing by using a filter, like "orders from the last month" or "customers from Canada". In this guide, you'll see all the ways to add filters to charts and tables in Metabase, and learn some filtering tips and tricks. If you want to learn how to work with dashboard filters, check out the [tutorial on dashboard filters](./dashboard-filters.md) instead.

We assume that you already know how to [Ask a question in the query builder](./ask-a-question.md).

## Filter by a column

- When viewing a table, you can click on the column header to filter by that column:

  ![Table column with a filter](https://cdn.metabase.com/docs/5295ce5499e9d9bc2e493126ab1e06d708b5b8b664ab690174685fc04ef365a2/column-filter.png?w=1100&h=742)

- In the query builder you can add a Filter block and select a column to filter on. Check out [Ask a question in the query builder](./ask-a-question.md) for a tutorial on the query builder!

## Filter based on a data point

You can filter based on a data point with a single click:

- When viewing a table, click on a cell to filter the entire table based on that cell’s value

  ![Table cell with a filter popup](https://cdn.metabase.com/docs/a2afde702a05469c68c337e62005519e32fcc74fd247bc29549da17565dc1aa8/cell-filter.png?w=1140&h=460)

- When viewing a chart, click on a part of the chart (a data point, a bar, a pie segment, and so on) to filter the chart based on the data point’s values:

  ![Chart data point with a filter popup](https://cdn.metabase.com/docs/6189b582edc395635949534cd14ccaa8432507292ab76d7818bd9da92fbb3609/chart-point-filter.png?w=2152&h=966)

  To see this in action, go to the “E-commerce Insights” dashboard in the Examples collection that comes with every new Metabase instance, and try clicking on different parts of the "Revenue and orders over time" chart.

## Filter a time series chart

On charts with a date breakout, you’ll have a widget at the bottom of the screen to restrict or expand the date range:

![Date widget on a time series chart](https://cdn.metabase.com/docs/d58d11a497f6231aa962122cb186dcd2db134a1722cb0c0b4e59bcbb8db6b063/date-widget.png?w=1740&h=632)

## Add multiple filters at once

![Click the plus button to add another filter before running the query](https://cdn.metabase.com/docs/994ea9394f73d974397841c0a4ae6581ef50170d4bf0a1281e08965159cda3a2/add-multiple-filters.png?w=1551&h=507)

When viewing a table or a chart, you can add multiple filters at once, without applying the filter each time. To add more filters, click on the “Filter” button at the top right. To add more filters without running them, click on the **+** button. To run your query once you've added your filters, hit the **Play** button at the center of the screen.

This is helpful when you have large tables. If you add filters one by one, Metabase will send a query to your database every time you add another filter. If you add multiple filters at once, Metabase will only send one query.

Metabase will filter for records that satisfy all the filter conditions at once (in other words, it will combine filters with `AND`). If you want to combine filters using OR, you can use [Custom expressions](../questions/query-builder/expressions.md).

## Filter using custom expressions

If you want to build more complex filters that combine conditions on multiple fields like “all Widgets under $30 or all Gizmos under $50 sold on holiday weekends”, or search for text patterns like “All reviews containing ‘Metabase’ and ‘awesome’ in the same sentence”, you can use Metabase’s [Custom expressions](../questions/query-builder/expressions.md).

Custom expressions also let you use Boolean expressions like AND, OR, and NOT to create more complex logic. For example, you can add a filter like this:

```sql
([Category] = 'Widget' AND [Subtotal] < 30) OR ([Category] = 'Gizmo' AND [Subtotal] < 50)
```

Check out our [tutorial on custom expressions](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/questions/custom-expressions) to learn more.

## Filtering tips

### Filter summarized data

Metabase allows you to filter your summaries. For example, if you computed a total revenue by product category, you can then filter for categories with total revenue greater than \$10000.

To filter a summary:

- In the query builder: add a Filter block after the Summarize block:

  ![Filter summary](https://cdn.metabase.com/docs/5c272d33b32502192d08a6ac25780bbab1dc064756ef6e0636714b452482df52/filter-summary-qb.png?w=3022&h=1126)

- When viewing a chart or a table: click on the “Filter” button and select “Summaries” from the left sidebar

  ![Filter summary in modal](https://cdn.metabase.com/docs/fd25019effd7c198045d4241e52b1d15c38cb3225cf7cf1d2df299bb039df930/filter-summary-modal.png?w=2242&h=618)

### Filter for multiple values

Some filter types allow you to filter for multiple values at once. In dropdown filters, you can select multiple values by clicking on checkboxes. In text box filters like “Contains” and “Starts with”, you can press “,” (comma) after entering a value to add another value.

![Contains filter with two values](https://cdn.metabase.com/docs/2a4062309a4a7a8ade7e8883bf2bd9ecafaa246cd3b8770628fec250d4930b2d/contains-two-filters.png?w=1024&h=584)

The logic of how Metabase combines values on the same filter depends on whether you add multiple values in a single filter, or use a separate filter for each value:

- A single filter `Name Contains: anna, marie` will search for records that contain “anna” **or** “marie”
- Two filters `Name Contains: anna`, `Name Contains: marie` will search for records that contain “anna” **and** “marie” at the same time.

You can get more control over how Metabase combines filters by using custom expressions.

### “Last period” date filters

Last or previous period filters will include dates up until the end of the previous _complete_ period. For example, if today is **Thursday, August 8, 2024,** and your Metabase [is configured to have Monday as the first day of the week](../configuring-metabase/localization.md#first-day-of-the-week), then the Last period filters behave like this:

| Filter          | Dates                                       |
| --------------- | ------------------------------------------- |
| Last year       | Jan 1, 2023 – Dec 31, 2023                  |
| Last 2 years    | Jan 1, 2022 – Dec 31, 2023                  |
| Last 4 quarters | Jul 1, 2023 – Jun 30, 2024                  |
| Last 12 months  | Aug 1, 2023 – Jul 31, 2024                  |
| Last 52 weeks   | Aug 7, 2023 (Monday) – Aug 4, 2024 (Sunday) |
| Last 365 days   | Aug 9, 2023 – Aug 7, 2024                   |

So select the period granularity based on the last complete period that you want to include. For example, if you wanted to include all _days_ from Aug 1, 2024 to Aug 7, 2024, you should select "Last 7 _days_" instead of "Last week".

Metabase shows you the date range included in your filter, so make sure to check that the date range matches what you expect!

#### "Include current period" in date filters

When using a “Last period” filter, you can choose to include the current period. In this case, Metabase uses the filter determined by the Last Period, and adds another _full_ period that includes the current date. This might give date ranges that extend into the future.

If today is **Thursday, August 8, 2024,** and your week starts on Monday, then the Last period filters **with Include current period toggled on** behave like this:

| Filter                                   | Dates                                                     |
| ---------------------------------------- | --------------------------------------------------------- |
| Last year including current period       | Jan 1, 2023 – Dec 31, 2024                                |
| Last 2 years including current period    | Jan 1, 2022 – Dec 31, 2024                                |
| Last 4 quarters including current period | Jul 1, 2023 – Sep 30, 2024                                |
| Last 12 months including current period  | Aug 1, 2023 – Aug 31, 2024                                |
| Last 52 weeks including current period   | Aug 7, 2023 (Monday) – Aug 11, 2024 (Sunday)              |
| Last 365 days including current period   | Aug 9, 2023 – Aug 8, 2024 (Note that 2024 is a leap year) |

### Filter for text

For tips on filtering for text, check out our tutorial [Searching in tables](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/questions/searching-tables).

### Filter type is controlled by field metadata

Once you’ve been using Metabase for a while, you might notice that there are different types of filters: there are dropdowns, search boxes, checkboxes, and others. The type of filter is determined by the field’s metadata. Learn more about [editing metadata](../data-modeling/metadata/metadata-editing.md).

## Limit data

You can limit the data Metabase shows in a table or on a chart. For example, if you're counting orders by product category, you can tell Metabase to just show top 3 categories by number of orders instead of showing all of them.

This is different from filtering — filters look for records satisfying a condition, but limiting the results just shows a certain number of records regardless of their values.

When displaying a table or chart, Metabase automatically limits the results to 2,000 rows (or 10,000 rows for summarized results), but you can set a lower limit:

- In the query builder, add a row limit block by clicking on the gray "Row limit" button.

  You can add a row limit block anywhere in your query, but keep in mind that the next stages after the row limit block will work with data that's restricted by the row limit.

- While viewing a table or a chart, click on "Showing X rows" in the bottom right corner, edit the limit, and hit "Enter":

  ![Limit table view](https://cdn.metabase.com/docs/2476256c62de8ea08fcd048196237614ab16a19f05c4392ada292f9729ec0fb9/limit-display.png?w=938&h=324)

By default, Metabase won't display more than 2,000 rows (or 10,000 rows for summarized results) to avoid overloading your browser.
