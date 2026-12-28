---
title: Making dashboards faster
summary: Find out why a dashboard is slow, then speed it up by asking for less data, caching results, and preparing your data ahead of time.
---

# Making dashboards faster

A dashboard is as fast as the queries behind its cards. To speed up a dashboard, you can run fewer queries, save their results, or give your database less work to do for each query.

## Quick fixes to try first

If you can edit the dashboard:

- [Set default filter values](#set-default-filter-values), so the dashboard loads last month's data instead of everything you've got.
- [Move some cards to another tab](#split-big-dashboards-into-tabs). Metabase only loads the cards on the tab you're viewing.
- [Turn off auto-apply for filters](#turn-off-auto-apply-for-filters), so the dashboard doesn't reload each time someone changes a filter.

If you're an admin, [turn on caching](#cache-answers-to-questions), so people don't have to wait for results that Metabase already has.

If you can't do any of these, send this page to the person who maintains the dashboard, and tell them which cards are slow.

If those fixes aren't enough, [find out what's slow](#find-out-whats-slow) before you make bigger changes.

## Find out what's slow

First, work out whether you have one slow card or a slow dashboard:

1. Load the dashboard and watch which cards come in last. If a card shows a snail icon, hover over the icon to see how long the card usually takes.
2. Click the title of a slow card to open its question, and see how long the question takes to load by itself. If you've turned on caching, refresh the question so you're not timing saved results.
3. Compare the two:
   - **The question is slow by itself.** Work on that question: [ask for less data](#ask-for-less-data), or [prepare the data ahead of time](#organize-data-to-anticipate-common-questions).
   - **The question is fast by itself, but slow on the dashboard.** The cards are competing for your database. [Split up the dashboard](#split-big-dashboards-into-tabs) or [cache its results](#cache-answers-to-questions).

If everything is slow, check whether the problem is your database or your Metabase. [Get the question's SQL](../../questions/query-builder/editor.md#viewing-the-native-query-that-powers-your-question) and run the query directly against your database. If the query takes about as long as it does in Metabase, keep reading. If the query is much faster outside of Metabase, see [Metabase at scale](./metabase-at-scale.md).

### See which dashboards and questions are slowest

{% include plans-blockquote.html feature="Usage analytics" %}

The **Performance overview** dashboard in [Usage analytics](../../monitor/usage-analytics.md) shows your slowest dashboards and questions. Start with the ones that are both slow and popular.

## Ask for less data

Do you need all the data you're querying? If people only act on last week's numbers, the dashboard doesn't need to load five years of them.

- **Filter by time and place.** A question about one month or one country gives your database less to read than a question about all of them.
- **Remove what you don't use.** Drop columns that no one looks at, and joins to tables that the question doesn't need.
- **Summarize instead of listing rows.** If people need a total, show the total, and let them [click through](../../dashboards/interactive.md) to the details.
- **Move cards that people rarely check.** If a card only matters once a month, put it on a dashboard that people open once a month.

If you write your own SQL, see [Best practices for writing SQL queries](https://www.metabase.com/learn/sql/working-with-sql/sql-best-practices).

### Set default filter values

Without a default value, a dashboard's date filter doesn't limit anything until someone picks a date, so the dashboard starts by querying all of your data. [Set a default value](../../dashboards/filters.md#set-a-default-filter-value) that covers what most people come for, like the previous 30 days. People can still pick a longer range when they need one, and Metabase [remembers the last values](../../dashboards/filters.md#metabase-remembers-your-last-filter-values) that each person picked.

A filter only affects the cards it's [connected to](../../dashboards/filters.md#connecting-a-filter-or-parameter-widget-to-dashboard-cards), so check that your slowest cards are connected.

### Split big dashboards into tabs

When you open a dashboard, Metabase runs the queries for the cards on the current tab. The other [tabs](../../dashboards/introduction.md#dashboard-tabs) wait until someone opens them. Put the cards that everyone needs on the first tab, and the details on the others.

If the tabs answer different questions for different people, consider making separate dashboards instead, and [linking them together](../../dashboards/interactive.md#custom-destinations).

### Turn off auto-apply for filters

By default, a dashboard reloads its results each time someone changes a filter. If people usually change three filters at a time, they wait through three reloads to get to the one they want. When you [turn off auto-apply](../../dashboards/filters.md#auto-apply-filters), people change all of their filters, then click **Apply** once.

## Cache answers to questions

If your data updates once a day, there's no reason to run the same query fifty times a day. With [caching](../../configuring-metabase/caching.md), Metabase saves a question's results and shows people the saved results until they expire.

Admins can turn on caching for everything in _Admin > Performance > Database caching_. On all plans, you can use the adaptive policy, which decides how long to keep results based on how long the query takes to run: the slower the query, the longer Metabase keeps its results.

The trade-off is that people can see older data, so match the cache to how often the data changes and how fresh people need it to be.

If someone needs the latest numbers before the cache expires, they can open the question and click the **Clear cache and refresh** button in the upper right. For a card on a dashboard, click the card's title to open its question first. Reloading the dashboard in the browser still shows the saved results. On Pro and Enterprise plans, people with [curate access](../../permissions/collections.md#curate-access) to the dashboard's collection can also [clear the cache](../../configuring-metabase/caching.md#clearing-the-cache) for the whole dashboard.

### Match caching to your data's schedule

{% include plans-blockquote.html feature="Duration and schedule caching policies" is_plural=true %}

You can set a different [caching policy](../../configuring-metabase/caching.md#set-caching-policies-for-dashboards-questions-and-databases) for each database, dashboard, or question, and have results expire after a set time or on a schedule. For example, if your data loads every night at 3 AM, set the dashboard's cache to expire at 4 AM each day.

### Load the cache before people need it

{% include plans-blockquote.html feature="Refresh cache automatically" %}

When cached results expire, the next person to open the dashboard has to wait for the queries to run. To spare that person, turn on [Refresh cache automatically](../../configuring-metabase/caching.md#refresh-cache-automatically). Metabase then reruns the queries as soon as the results expire.

Metabase can't refresh the cache automatically with [some permissions setups](../../configuring-metabase/caching.md#some-permissions-setups-are-incompatible-with-automatic-cache-refreshing), like row and column security.

## Organize data to anticipate common questions

If a question is still slow after you've trimmed it down, change the data that the question reads. You'll need someone who can create tables or indexes in your database.

Do this for the questions that people ask all the time, not for every question. Ask people which dashboards they rely on, and start there.

### Aggregate data ahead of time with summary tables

A summary table stores results that your database would otherwise work out each time someone loads the dashboard. Say you have an orders table with millions of rows, and a dashboard that shows daily revenue. Instead of adding up every order on each load, add up the orders once a night, and save one row per day:

```sql
SELECT
  CAST(created_at AS DATE) AS order_date,
  COUNT(*) AS orders,
  SUM(total) AS revenue
FROM orders
GROUP BY CAST(created_at AS DATE)
```

Then point the dashboard's questions at the new table, which only has 365 rows for each year of orders.

You can create and update summary tables in Metabase with [transforms](../../data-modeling/transforms/transforms-overview.md). A transform runs a query, saves the results as a table in your database, and can rerun [on a schedule](../../data-modeling/transforms/jobs-and-runs.md). If the source table is huge, an [incremental transform](../../data-modeling/transforms/transforms-overview.md#incremental-transforms) only processes the new rows.

If your database [doesn't support transforms](../../data-modeling/transforms/transforms-overview.md#databases-that-support-transforms), or you already use another tool to prepare data, create the table there. A [materialized view](https://en.wikipedia.org/wiki/Materialized_view) also works, as long as something refreshes the view when your data changes.

When people need the individual orders behind a total, use a [custom destination](../../dashboards/interactive.md#custom-destinations) to send them to a question that queries the original table.

### Denormalize data

If your questions keep joining the same tables, join them once and save the result as one wide table. For example, combine orders with the customer and product columns that people filter by. You'll store some data more than once, but your database can skip the joins. You can use a transform here, too.

### Index frequently queried columns

An index helps your database find rows without reading the whole table. Good candidates are the columns that people filter and join by most, usually dates and IDs:

```sql
CREATE INDEX orders_created_at_index ON orders (created_at)
```

If people usually filter by the same few columns together, try one index that covers all of them.

Each index takes up space and slows down writes, so add indexes for the queries that matter, and check that the queries got faster. Your database can tell you which queries take the most time. In PostgreSQL, for example, use [pg_stat_statements](https://www.postgresql.org/docs/current/pgstatstatements.html).

To see whether a query uses your index, run the query with `EXPLAIN`. For a walkthrough, see [SQL performance tuning](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/sql-performance-tuning).

If you're indexing a table that a transform created, [add the index in Metabase](../../data-modeling/transforms/transforms-overview.md#add-indexes-to-a-transforms-table). Otherwise, you'll lose the index the next time the transform rebuilds the table.

Many data warehouses don't use this kind of index. Look for their equivalent, like partitions and clustering in BigQuery, or sort keys in Redshift.

### Pull data out of JSON and slot its keys into columns

If you store JSON in a single column, your database has to dig through that JSON to get to one value. Extract the keys that people ask about into their own columns, with a transform or wherever you load your data.

For some databases, Metabase can [unfold JSON](../../data-modeling/metadata/json-unfolding.md) so that keys look like columns. Unfolding makes JSON easier to query, but the data is still stored as JSON. If those queries are slow, use real columns and turn unfolding off.

## Give analytics its own database

If your dashboards share a database with your app, they compete with your app for the same resources. Moving your analytics elsewhere is more work than anything above, so try the other fixes first.

### Replicate your database

Create a read-only copy of your production database, and connect Metabase to the copy. That way, long-running dashboard queries don't take resources away from your app, and your app doesn't take resources away from your dashboards.

A replica can lag behind your production database, so check that its data is fresh enough for your dashboards.

Transforms need to write to the database, so if you want to use transforms with a read-only replica, see [Writable connection](../../databases/writable-connection.md).

### Consider a database optimized for analytics

Databases like PostgreSQL and MySQL are built to read and write a few rows at a time, like when someone places an order. Data warehouses, like BigQuery, Redshift, and Snowflake, are built to read a few columns from a lot of rows, like when someone adds up every order from last year.

If you've tried everything else and your questions still take too long, see [Which data warehouse should you use?](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/which-data-warehouse)

## Further reading

- [My dashboard is slow](../../troubleshooting-guide/my-dashboard-is-slow.md)
- [Troubleshooting database performance](../../troubleshooting-guide/db-performance.md)
- [Caching query results](../../configuring-metabase/caching.md)
- [Metabase at scale](./metabase-at-scale.md)
- [SQL performance tuning](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/sql-performance-tuning)
- [BI dashboard best practices](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/dashboards/bi-dashboard-best-practices)
