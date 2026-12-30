---
title: Making dashboards faster
summary: Find out why a dashboard is slow, then speed it up by asking for less data, caching results, and preparing your data ahead of time.
---

# Making dashboards faster

Each card on a dashboard runs a query, so dashboards usually get slow because they run too many queries, or because some of those queries take a long time. This guide covers what you can change in Metabase, then what you can change in your database.

## Quick fixes to try first

If you can edit the dashboard:

- [Set default filter values](#set-default-filter-values), so the dashboard doesn't load all of your data every time.
- [Move some cards to another tab](#split-big-dashboards-into-tabs). Metabase only loads the cards on the tab you're viewing.
- [Turn off auto-apply for filters](#turn-off-auto-apply-for-filters), so the dashboard doesn't reload each time someone changes a filter.

If you're an admin, [turn on caching](#cache-answers-to-questions), so Metabase can reuse results instead of querying your database again.

If you don't have permission to change these settings, ask the person who maintains the dashboard, and let them know which cards are slow.

## Find out what's slow

If the quick fixes don't help, check whether the problem is a particular card or the dashboard as a whole:

1. Load the dashboard and watch which cards come in last. If a card shows a snail icon, hover over the icon to see how long the card usually takes.
2. Click the title of a slow card to open its question, and see how long the question takes to load by itself. If you've turned on caching, refresh the question so you're not timing saved results.
3. If the question is slow by itself, try [asking for less data](#ask-for-less-data) or [reorganizing the data](#organize-data-to-anticipate-common-questions) that the question uses.
4. If the question is only slow on the dashboard, the dashboard is probably running too many queries at once. Try [splitting the dashboard into tabs](#split-big-dashboards-into-tabs) or [caching results](#cache-answers-to-questions).

If all of your dashboards are slow, the problem could be your database or your Metabase. To find out which, [get the question's SQL](../../questions/query-builder/editor.md#viewing-the-native-query-that-powers-your-question) and run the query directly against your database. If the query is just as slow there, the rest of this guide should help. If it's much faster, take a look at [Metabase at scale](./metabase-at-scale.md).

### See which dashboards and questions are slowest

{% include plans-blockquote.html feature="Usage analytics" %}

The **Performance overview** dashboard in [Usage analytics](../../monitor/usage-analytics.md) shows your slowest dashboards and questions. Start with the slow ones that people use a lot.

## Ask for less data

This is so obvious that it often gets overlooked, but it should be the first place to start. Do you really need to look at the last quarter's worth of data every day? Or every transaction for every country?

You can save a lot of time by filtering your questions by date or location, and by removing columns and joins that you don't need. If people mostly look at a total, show them the total, and let them [click through](../../dashboards/interactive.md) to the individual records.

Even if you do need all of that information, you might not need it every day. Consider moving some cards to another dashboard that people only review weekly or monthly.

If you write your own SQL, see [Best practices for writing SQL queries](https://www.metabase.com/learn/sql/working-with-sql/sql-best-practices).

### Set default filter values

If a date filter doesn't have a default value, the dashboard queries all of your data until someone picks a date. [Set a default value](../../dashboards/filters.md#set-a-default-filter-value) that works for most people, like the previous 30 days. People can still change the filter, and Metabase [remembers the last values](../../dashboards/filters.md#metabase-remembers-your-last-filter-values) that each person picked.

A filter only affects the cards it's [connected to](../../dashboards/filters.md#connecting-a-filter-or-parameter-widget-to-dashboard-cards), so check that your slowest cards are connected.

### Split big dashboards into tabs

When you open a dashboard, Metabase runs the queries for the cards on the current tab. It doesn't run the queries on other [tabs](../../dashboards/introduction.md#dashboard-tabs) until someone opens them, so you can put the most important cards on the first tab and move the rest.

If different groups of people use different tabs, you could also create a dashboard for each group, and [link the dashboards together](../../dashboards/interactive.md#custom-destinations).

### Turn off auto-apply for filters

By default, a dashboard reloads its results each time someone changes a filter. If people tend to change several filters at a time, [turn off auto-apply](../../dashboards/filters.md#auto-apply-filters). The dashboard will only reload when they click **Apply**.

## Cache answers to questions

You don't need to wait for data that's already loaded. With [caching](../../configuring-metabase/caching.md), Metabase saves the results of a question, and shows people those results until they expire. If your data only updates once a day, most people won't need anything newer.

Admins can turn on caching for everything in _Admin > Performance > Database caching_. The adaptive policy is available on all plans. It keeps results from slow queries for longer than results from fast ones.

Cached results can be out of date, so think about how often your data changes when you decide how long to keep them.

If someone needs the latest numbers before the cache expires, they can open the question and click the **Clear cache and refresh** button in the upper right. For a card on a dashboard, click the card's title to open its question first. Reloading the dashboard in the browser still shows the saved results. On Pro and Enterprise plans, people with [curate access](../../permissions/collections.md#curate-access) to the dashboard's collection can also [clear the cache](../../configuring-metabase/caching.md#clearing-the-cache) for the whole dashboard.

### Match caching to your data's schedule

{% include plans-blockquote.html feature="Duration and schedule caching policies" is_plural=true %}

You can set a different [caching policy](../../configuring-metabase/caching.md#set-caching-policies-for-dashboards-questions-and-databases) for each database, dashboard, or question, and have results expire after a set time or on a schedule. For example, if your data loads every night at 3 AM, set the dashboard's cache to expire at 4 AM each day.

### Load the cache before people need it

{% include plans-blockquote.html feature="Refresh cache automatically" %}

When cached results expire, the next person to open the dashboard has to wait for the queries to run. If you turn on [Refresh cache automatically](../../configuring-metabase/caching.md#refresh-cache-automatically), Metabase reruns the queries as soon as the results expire, so no one has to wait.

Metabase can't refresh the cache automatically with [some permissions setups](../../configuring-metabase/caching.md#some-permissions-setups-are-incompatible-with-automatic-cache-refreshing), like row and column security.

## Organize data to anticipate common questions

The next best thing you can do is organize your data in a way that anticipates the questions people will ask. For most of these changes, you'll need someone who can create tables or indexes in your database.

Changing your tables takes some work, so ask people which questions and dashboards are important to them, and start with those.

### Aggregate data ahead of time with summary tables

Say you have an orders table with millions of rows, and a dashboard that shows daily revenue. Each time someone loads the dashboard, your database has to add up all of those orders. You could instead run a query like this one every night, and save the results to a summary table:

```sql
SELECT
  CAST(created_at AS DATE) AS order_date,
  COUNT(*) AS orders,
  SUM(total) AS revenue
FROM orders
GROUP BY CAST(created_at AS DATE)
```

The summary table has one row per day, so questions that use it have a lot less data to go through.

You can create and update summary tables in Metabase with [transforms](../../data-modeling/transforms/transforms-overview.md). A transform runs a query, saves the results as a table in your database, and can rerun [on a schedule](../../data-modeling/transforms/jobs-and-runs.md). If the source table is huge, an [incremental transform](../../data-modeling/transforms/transforms-overview.md#incremental-transforms) only processes the new rows.

If your database [doesn't support transforms](../../data-modeling/transforms/transforms-overview.md#databases-that-support-transforms), or you already use another tool to prepare data, create the table there. A [materialized view](https://en.wikipedia.org/wiki/Materialized_view) also works, as long as something refreshes the view when your data changes.

When people need the individual orders behind a total, use a [custom destination](../../dashboards/interactive.md#custom-destinations) to send them to a question that queries the original table.

### Denormalize data

In some cases, it might make sense to combine multiple tables into a larger table with more columns. For example, you could add customer and product information to your orders table. You'll end up storing some redundant data, but your database won't have to join those tables for every question. You can use a transform for this, too.

### Index frequently queried columns

An index helps your database find rows without reading the whole table. The columns that most often need indexes are dates and IDs that people filter or join by:

```sql
CREATE INDEX orders_created_at_index ON orders (created_at)
```

If people often use multiple filters on a single table, look into compound indexes, which cover more than one column.

Indexes take up space and slow down writes, so it doesn't make sense to index everything. To find the queries that take the most time, check your database's own statistics. PostgreSQL, for example, has [pg_stat_statements](https://www.postgresql.org/docs/current/pgstatstatements.html).

To see whether a query uses your index, run the query with `EXPLAIN`. For a walkthrough, see [SQL performance tuning](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/sql-performance-tuning).

If you're indexing a table that a transform created, [add the index in Metabase](../../data-modeling/transforms/transforms-overview.md#add-indexes-to-a-transforms-table). Otherwise, you'll lose the index the next time the transform rebuilds the table.

Many data warehouses don't use this kind of index. Look for their equivalent, like partitions and clustering in BigQuery, or sort keys in Redshift.

### Pull data out of JSON and slot its keys into columns

If you store JSON objects in a single column, your database has to read the JSON even if you're only interested in a single key. Consider extracting the keys that people use into their own columns. You can do this with a transform, or when you load the data into your database.

For some databases, Metabase can [unfold JSON](../../data-modeling/metadata/json-unfolding.md) so that keys look like columns. The data is still stored as JSON, though, so if those queries are slow, you're better off with real columns.

## Give analytics its own database

If Metabase is connected to the same database as your app, your dashboards and your app compete for resources. Moving your analytics to another database is a bigger project, so try the other fixes first.

### Replicate your database

You can create a replica of your production database, and connect Metabase to the replica. That way, long-running queries from Metabase won't interfere with the day-to-day operations of your production database.

A replica can lag behind your production database, so check that its data is fresh enough for your dashboards.

Transforms need to write to the database, so if you want to use transforms with a read-only replica, see [Writable connection](../../databases/writable-connection.md).

### Consider a database optimized for analytics

Databases like PostgreSQL and MySQL are designed for transactions, like saving an order when someone checks out. They can handle analytics too, but as your data grows, you may want a data warehouse like BigQuery, Redshift, or Snowflake, which are designed for summarizing large amounts of data.

If you've done all of the above and your dashboards are still too slow, see [Which data warehouse should you use?](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/which-data-warehouse)

## Further reading

- [My dashboard is slow](../../troubleshooting-guide/my-dashboard-is-slow.md)
- [Troubleshooting database performance](../../troubleshooting-guide/db-performance.md)
- [Caching query results](../../configuring-metabase/caching.md)
- [Metabase at scale](./metabase-at-scale.md)
- [SQL performance tuning](https://www.metabase.com/learn/grow-your-data-skills/data-landscape/sql-performance-tuning)
- [BI dashboard best practices](https://www.metabase.com/learn/metabase-basics/querying-and-dashboards/dashboards/bi-dashboard-best-practices)
