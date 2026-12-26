---
title: Metrics
redirect_from:
  - /docs/latest/administration-guide/07-segments-and-metrics
  - /docs/latest/data-modeling/segments-and-metrics
  - /docs/latest/data-modeling/metrics
summary: Metrics are reusable, standardized aggregations that let your team consistently define important numbers across your Metabase.
---

# Metrics

Metrics define the official way to calculate important numbers for your team.

![Metric home page](https://cdn.metabase.com/docs/d01e219221520f9345db7162caaffc93bc4e56e0965cbc719142ce4effad00ee/metric.png)

Metrics are like pre-defined calculations: create your aggregations once, save them as metrics, and use them whenever you need to analyze your data.

For example, you may want to create a metric that calculates revenue, so people can refer to revenue in their own questions. That way you standardize how revenue is calculated (so you don't end up with five different calculations for the revenue).

## How metrics work

Think of a metric like a reusable formula. For example, you can create a metric on a `Survey` table that calculates `(CountIf([Score] >= 9) - CountIf([Score] <= 6)) / Count()` (a.k.a. Net Promoter Score). Now other people in your Metabase, instead of writing their own version of NPS, can simply look up that agreed-upon NPS metric, or refer to it in the [query builder](../../questions/query-builder/editor.md) when creating new questions.

Metrics have three components:

- [**Data source**](#metric-data-sources): metrics are associated with a specific data source and can be used in any question built on that data source.
- [**Formula**](#metric-formula): the aggregation's definition.
- [**Dimensions**](#metric-dimensions): the fields people can use to break out and filter the metric, including an optional default dimension Metabase uses to display it.

Metabase will show the metrics as an option in the query builder along with the basic aggregations like Count or Sum.

If you use a metric as your aggregation, Metabase will replace the metric with the saved formula behind the scenes. See [Use metrics in the query builder](#use-metrics-in-the-query-builder).

Metrics live in collections. You can save metrics into the [Library](./library.md) collection to surface your org's official curated metrics and encourage people to use them for their own questions.

## Use metrics in the query builder

When you start a question on a [data source that has a metric defined](#metric-data-sources), Metabase will show you metrics on that data source in the **Summarize** block under **Metrics**.

![Common metrics](https://cdn.metabase.com/docs/21ef14d3dacc46585f0b75129b72070411655767abe4940d43a537882e2f99cf/common-metrics.png)

Custom metrics work just like built-in metrics (Count, Sum etc): you can break out metrics by dimensions, include multiple metrics, and refer to metrics in custom expressions.

![Metric built on top of other metrics](https://cdn.metabase.com/docs/7e6e58d3715f12879094baa6f416c4a086d802d39ae87da6755d22f28294b947/use-metric-in-qb.png)

You can also pick a metric as a data source when creating a new question. Metabase adds the metric in the **Summarize** step, and you can group the results by any column from the metric's source data.

## Create a metric

A metric consists of three parts: the data source, the formula that defines how a metric is computed, and its dimensions.

To create a metric:

1. Bring up the command palette with cmd/ctrl + k (that’s cmd + k for Macs, or ctrl + k for Windows PCs) and search for **New metric**

   You can also create a new metric by going to **Browse > Metrics** in the navigation sidebar and clicking on **+**.

   If you're creating a [Library metric](./library.md#metrics), you can also go to [Data Studio > Semantic layer](./library.md) and click **+ New > Metric**.

2. Select your starting data. You can start from a table, saved question, model, or another metric.

   A metric will be usable only on the data source you defined it on.

3. Define your metric. The metric editor is similar to the regular query builder, with one key difference:

   - The [**Formula**](#metric-formula) block is where you define your aggregation. You can use [custom expressions](../../questions/query-builder/expressions.md) to write the formula, for example `SumIf([Total], [Plan] != 'free')`.

   ![Formula](https://cdn.metabase.com/docs/a8be3a0db8c4bcf4e5a14e4d330795cd1063a4adb23eb54b5b772457eaef1d27/formula.png)

   Only the data and formula steps are required to define a metric. You can join and filter data before the formula step.

4. Click **Save**. Metrics live in collections, so you'll need to pick a collection for the metric to save.

   After saving, you can curate the metric's [dimensions](#metric-dimensions) on the **Dimensions** tab.

## Edit a metric

To edit a metric:

1. Navigate to the metric you want to edit.

   You can visit the metric in its collection, find it in the [metrics browser](#see-all-metrics), or search for it.

2. To edit the metric's definition, switch to the **Definition tab**.

   ![Metric definition](https://cdn.metabase.com/docs/136a1461be2f325e74422d0982b67568db39f48abf79c6b85f39f88cfc87453e/metric-definition.png)

   If you edit the metric's definition, all questions that use the metric will immediately start using the new definition.

3. Save your changes.

## Explore, compare, and do math with metrics

To break metrics out by different dimensions, compare metrics and [measures](./measures.md), and do math with metrics (like add or divide metrics by each other), check out the [Metrics explorer](../../questions/metrics-explorer.md).

![Metrics explorer](https://cdn.metabase.com/docs/755f42cc6f248283236a6df522f133a722bea72bb656e6c2f89795c32b13ed08/metric-explorer.png)

To see a metric in the Metrics explorer, visit the metric and click **Explore** in the top right corner. You can add more metrics, breakouts, and filters to compare metrics along different dimensions.

## Metric data sources

Metrics are attached to a specific data source. This means that if you define a "Net Promoter Score" metric on the `Survey` table, you will be able to use the metric in any question that is built on the `Survey` table, but _only_ in questions that are built on the `Survey` table (and not, for example, any model or saved question that itself uses the `Survey` table).

You can build metrics on tables, saved questions, models, and other metrics.

We don't recommend using joins in metric definitions. If you need to build a metric that uses information from multiple tables, consider making a [transform](../transforms/transforms-overview.md) to join those tables, _then_ create a metric on the table the transform creates.

## Metric formula

The formula is the core of the metric. It's the thing you are aggregating, and it's required when defining a metric.

You can use [custom expressions](../../questions/query-builder/expressions.md) to define a metric, for example:

```
 (CountIf([Score] >= 9) - CountIf([Score] <= 6) ) / Count() * 100
```

A metric formula must be an _aggregation_ of a column, meaning you can have a formula like `Sum([Price])` which will add up all the values in the `Price` column across all records, but you can't have a formula like `[Price] + [Tax]` which adds two values on a per-record basis. If you want to create a "calculated" column, consider creating a [transform](../transforms/transforms-overview.md) or [model](../models/models.md) instead.

We don't recommend adding filters into the metric definition to avoid filter conflicts when using metrics in the query builder. You can use conditional custom expressions like [`CountIf`, `SumIf`, and `DistinctIf`](../../questions/query-builder/expressions-list.md#aggregations) to create conditional aggregations.

You can reference other metrics when defining the formula for your metric.

## Metric dimensions

Metric dimensions are the fields people can use to break out and filter a metric, like grouping revenue by month or product category.

![Dimensions tab](https://cdn.metabase.com/docs/373e25b4aee94a1a45bfa7a1a37d2965a0e3f886cee014dc643a72667da34750/metric-dimensions.png)

By default, every column from a metric's source data serves as a dimension. You can curate a metric's dimensions to choose which fields appear as breakout and filter options. You can also set the default dimension Metabase uses to display the metric.

Metabase uses the curated dimensions as the breakout and filter options in the [Metrics explorer](../../questions/metrics-explorer.md), on the metric's **About** tab, and for dashboard filters. A dashboard filter can connect to the curated dimensions that match the filter's type.

Curated dimensions don't affect the [query builder](../../questions/query-builder/editor.md)'s filter and summarize pickers. When someone uses a metric in a question, they can filter and summarize by any column from the metric's source data.

### Curate a metric's dimensions

From the metric's **Dimensions** tab, you can:

- **Add dimensions**: Click **Available dimensions** and select fields from the source table, joined tables, or [related tables](#dimensions-from-related-tables).
- **Remove dimensions**: Select the checkbox next to each dimension, then click the trash icon. Dashboard filters can't use a dimension you remove.
- **Reorder dimensions**: Drag a dimension by its handle. Metabase lists dimensions in this order everywhere the metric appears.
- **Rename a dimension**: Click the dimension and enter a new name in the **Display name** field. Renaming doesn't affect the underlying field or other metrics that use the field.
- **Set a default dimension**: Click the dimension, then click **Set as default**. Metabase uses the default to display the metric. Without a default, the metric displays as a single number. To undo, click **Remove default**.
- **Set a time grouping**: Click a time dimension and select a default grouping from the dropdown.

### Dimensions from related tables

If the metric's source table has foreign keys, the **Available dimensions** list also includes fields from the related tables.

Metabase groups these fields under the name of the foreign key column, not the name of the related table. For example, if an `Orders` table has a `User ID` column pointing to a `People` table, the `People` fields appear in a group named **User**.

If a table links to the same related table through two different columns, Metabase creates groups named after each column. For example, if both a `Reporter ID` and an `Assignee ID` column point to a `Users` table, the `Users` fields appear under two groups: **Reporter** and **Assignee**.

## See all metrics

You can see all metrics on your instance:

- Open the left navigation sidebar and select **Metrics** under **Data**.
- Alternatively, bring up the command palette with cmd/ctrl + k (that’s cmd + k for Macs, or ctrl + k for Windows PCs) and search for **Browse metrics**.

## Metric permissions

Because metrics live in collections, are attached to a data source, and define a query, permissions for metrics are determined by a combination of [collection permissions](../../permissions/collections.md), ["View data" permissions](../../permissions/data.md#can-view-data-permission), and ["Create queries" permissions](../../permissions/data.md#create-queries-permissions).

| Metric action \ Permissions       | View data     | Create queries           | Collection |
| --------------------------------- | ------------- | ------------------------ | ---------- |
| **Create** or **edit** definition | Not "Blocked" | At least "Query builder" | Curate     |
| **View**                          | Not "Blocked" | Any                      | View       |
| **Use** in the query builder      | Not "Blocked" | At least "Query builder" | View       |

Anyone who has these permissions will be able to interact with the metric: for example, anyone with curate permissions to a collection, and "Create queries" permission on a data source will be able to create metrics in the collection that they can curate.

## Metrics in the Library

By adding metrics to your Library, the query builder will display the metrics more prominently in menus. See [Library metrics](./library.md#metrics).

## Verifying a metric

On [Pro](https://www.metabase.com/product/pro) and [Enterprise](https://www.metabase.com/product/enterprise) plans, you can [mark metrics as verified](../../exploration-and-organization/content-verification.md).

Prefer using the [Library](./library.md#metrics) to let people know which metrics they should use.

## Caching a metric

{% include plans-blockquote.html feature="Caching results of individual metrics" %}

You can cache results of a metric to improve performance:

1. Visit the metric.
2. Click **three dots** in the top right corner.
3. Click **Caching**.
4. Select the [caching policy](../../configuring-metabase/caching.md#cache-invalidation-policies).

See [Query caching](../../configuring-metabase/caching.md).

## Limitations

- For now, metrics are associated with a specific data source, and can't be used on any other data source, including on data sources derived from metric's original data source.
- Metrics are only available to the query builder. For defining reusable bits of SQL, check out [Snippets](../../questions/native-editor/snippets.md).
- You can't limit people from creating metrics on data sources they otherwise have permissions to query.

## Metric representation

{% include plans-blockquote.html feature="Serialization" %}

When you export a metric with [serialization](../../installation-and-operation/serialization.md) or [Git integration](./git-integration.md), Metabase writes the metric as a YAML file, called a [representation](../../installation-and-operation/representations.md). You can review changes to the file in a pull request, or have an [AI agent](../../ai/agent-driven-development.md) edit it.

This metric adds up the **Total** column in the Sample Database's **Orders** table. The example leaves out optional keys that are empty:

```yaml
name: Revenue
description: Sum of order totals.
entity_id: Bz4rY7pGc2JhUo9sDf1Ei
creator_id: person@example.com
display: scalar
type: metric
dataset_query:
  lib/type: mbql/query
  database: Sample Database
  stages:
    - lib/type: mbql.stage/mbql
      source-table:
        - Sample Database
        - null
        - ORDERS
      aggregation:
        - - sum
          - {}
          - - field
            - {}
            - - Sample Database
              - null
              - ORDERS
              - TOTAL
visualization_settings: {}
serdes/meta:
  - model: Card
```

A metric's file looks like a [question's file](../../questions/introduction.md#question-representation), except that its `type` is `metric`. The metric's [formula](#metric-formula) is under `aggregation`.

Questions refer to the metric by its `entity_id`. For example, here's the `aggregation` in a question that uses the metric:

```yaml
aggregation:
  - - metric
    - {}
    - Bz4rY7pGc2JhUo9sDf1Ei
```

For every key you can use, see the [full specification](../../installation-and-operation/representations.md#full-specification).

## Further reading

- [Measures](./measures.md)
- [Models](../models/models.md)
- [Segments](./segments.md)
- [Data tests](../tools/tests.md)
- [SQL Snippets](../../questions/native-editor/snippets.md)
