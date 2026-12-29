---
title: Questions
summary: Save a query, its results, and its visualization as a question you can organize, share, embed, and get alerts from.
redirect_from:
  - /docs/latest/users-guide/04-asking-questions
  - /docs/latest/users-guide/06-sharing-answers
---

# Questions

![Metabase question](https://cdn.metabase.com/docs/fd96b490ebfc230442c076130561bc6d1f181fcc36f5dd977c454153dac2a950/question.png)

Questions in Metabase are queries, their results, and their visualization. Questions are the basic analytical unit in Metabase. You can think about questions as saved queries that you can display as tables or charts. You can organize questions into collections and dashboards. You can [embed questions](../embedding/start.md), share links to them, export their results, and have them alert you when results are interesting.

## Creating a new question

You can create a new question from scratch, or build off of an existing question. To create a question from scratch click on **+ New** and select how you want to query your data:

- **+ New > Question** to create a question using the graphical query builder. See [Query builder](../questions/query-builder/editor.md).
  ![Query builder editor](https://cdn.metabase.com/docs/8e92d347eeaed80fb383a4be81dc3229bc42a0d4fac92a10fc192d9005ab2391/editor.png)

- **+ New > SQL/Native query** to create a question using the native/SQL query editor. See [Native editor](../questions/native-editor/writing-sql.md).

  ![Native editor](https://cdn.metabase.com/docs/d6f543313e87863a296893a577f3111f7eef086a05523746ce230de853015984/native-editor.png)

  Even if you know SQL, you should still check out the [graphical query builder](./query-builder/editor.md), as you can use it to build [interactive charts](../questions/visualizations/drill-through.md).
  You can also use [Metabot](../ai/metabot.md) to create questions using natural language. Just ask Metabot what you want to know about your data, and it can generate charts and queries for you.

## Saving questions

Once you've built your query and [visualized its results](./visualizations/visualizing-results.md), you can save a question to a [dashboard](../dashboards/introduction.md) (the default), or to a [collection](../exploration-and-organization/collections.md). You'll need to name the question, include an optional description, and save it to a dashboard or a collection.

### Saving questions to dashboards

Questions that live in a dashboard are only visible in that dashboard. These questions can't be used in other dashboards. You also can't use them as the starting data for new questions, or add them to [documents](../documents/introduction.md). Existing questions that start from a dashboard question keep working. To reuse a question outside its dashboard, [move it to a collection](#moving-questions-from-collections-to-dashboards-and-vice-versa).

When you save a question to a dashboard, you'll need to arrange the card on one of the dashboard's tabs, then save the dashboard.

### Saving questions to collections

Questions saved to a collection can be added to multiple dashboards. Moving a question from one collection to another collection won't have any effect on the dashboards the question has been added to. To save a question to a collection, you'll need to be in a group with [curate access](../permissions/collections.md#curate-access) to that collection.

### Checking for breaking changes

{% include plans-blockquote.html feature="Checking for breaking changes" %}

When a question, model, or metric is saved, Metabase will try to detect whether the changes you made would break any dependent entities. For example, if you removed a column from a question that other questions rely on, Metabase will warn you that those downstream questions will break.

![Check dependencies](https://cdn.metabase.com/docs/9c3cbc3ed7c581453c2d9a708e81f8c4e82b3a5aea7beaa9b8f4ab97dd243dbe/check-dependencies.png)

Currently, Metabase will look for broken column references. If you rename or remove a column, Metabase will likely flag the change as breaking downstream entities. But Metabase can't detect other types of changes like changing the column type or computation logic as breaking changes.

## Moving questions from collections to dashboards (and vice versa)

Whether you can move a question in a collection into a dashboard depends on how many other dashboards use that question.

You can move the question from a collection into a dashboard if either:

- No other dashboards use that question.
- The other dashboards that use that question live in collections you have [curate access](../permissions/collections.md#curate-access) to. In this case, Metabase will tell you which other dashboards use that question, and you'll have to decide whether you're okay with removing the question from those dashboards.

## Info about your question

Once you save a question, you can click on the **info** icon in the upper right to see some metadata about your question:

![Info sidesheet](https://cdn.metabase.com/docs/07100f05b4be85d06ee8627229424f926ede01b07e7c10f3cd3356e7e8e8342d/info-sidesheet.png)

- **Description**: You can add a description, and descriptions even support Markdown!
- **Details**: Who created the question and who edited it last, the collection or dashboard the question is saved in, and the data the question is based on.
- **_N_ fields**: The columns the question returns.
- **Linked tables**: The tables the question is linked to.
- **History**: See [history](../exploration-and-organization/history.md).

On Pro and Enterprise plans, click **Entity ID info** at the bottom of the info panel to see the question's Entity ID (which you can use with [Serialization](../installation-and-operation/serialization.md) to keep IDs consistent across multiple Metabases).

## Downloading your question's results

See [exporting results](./exporting-results.md).

## Verifying a question

See [content verification](../exploration-and-organization/content-verification.md).

## Bookmark a question

Click the **bookmark** icon to pin a question to your Metabase sidebar. See [Bookmarks](../exploration-and-organization/exploration.md#bookmarks).

## Turning a question into a model

You can turn a question saved to a collection into a model to let others know that the results make a good starting point for new questions. You can't turn a question saved to a _dashboard_ into a model. You'll first need to [move the question to a collection](#moving-questions-from-collections-to-dashboards-and-vice-versa). See [models](../data-modeling/models/models.md).

## Caching question results

{% include plans-blockquote.html feature="Caching question results" %}

See [caching per question](../configuring-metabase/caching.md#question-caching-policy).

## Setting up alerts

You can set up questions to run periodically and notify you if the results are interesting. Check out [alerts](./alerts.md).

## Viewing events on your chart

If your results are a time series, you can [display events along the x-axis](../exploration-and-organization/events-and-timelines.md).

## Deleting a question

See [delete and restore](../exploration-and-organization/delete-and-restore.md).

## Question representation

{% include plans-blockquote.html feature="Serialization" %}

When you export a question with [serialization](../installation-and-operation/serialization.md) or [Git integration](../data-modeling/semantic-layer/git-integration.md), Metabase writes the question as a YAML file, called a [representation](../installation-and-operation/representations.md). You can review changes to the file in a pull request, or have an [AI agent](../ai/agent-driven-development.md) edit it.

These examples use the Sample Database, and leave out optional keys that are empty. For every key you can use, see the [full specification](../installation-and-operation/representations.md#full-specification).

### Query builder question

This question counts orders by month, and shows the counts as a line chart:

```yaml
name: Orders per month
entity_id: Wd3nT8xKq5LmZ1vRb7YcP
creator_id: person@example.com
display: line
type: question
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
        - - count
          - {}
      breakout:
        - - field
          - temporal-unit: month
          - - Sample Database
            - null
            - ORDERS
            - CREATED_AT
visualization_settings:
  graph.dimensions:
    - CREATED_AT
  graph.metrics:
    - count
serdes/meta:
  - model: Card
```

- **`entity_id`**: The ID that other files use to refer to this question. The ID [stays the same across Metabases](../installation-and-operation/serialization.md#metabase-uses-entity-ids-to-identify-metabase-items).
- **`display`**: The type of chart.
- **`dataset_query`**: The query. `source-table` is the data, `aggregation` is the summary, and `breakout` is the grouping. Tables are listed as database, schema, and table, and fields add the field name. The schema is `null` here because the Sample Database doesn't have schemas.
- **`visualization_settings`**: The chart's settings. Here, they set the columns for the x-axis and y-axis.

To put the question in a collection, [add a `collection_id`](../installation-and-operation/representations.md#how-representation-files-are-organized).

### SQL question

A SQL question keeps its SQL under `native`, and its [variables](./native-editor/sql-parameters.md) under `template-tags`:

```yaml
{% raw %}
name: Orders over a minimum total
entity_id: Hs6jF2uNe9QaXk4wMg0Vt
creator_id: person@example.com
display: table
type: question
dataset_query:
  lib/type: mbql/query
  database: Sample Database
  stages:
  - lib/type: mbql.stage/native
    native: |-
      SELECT ID, CREATED_AT, TOTAL
      FROM ORDERS
      WHERE TOTAL > {{min_total}}
      ORDER BY TOTAL DESC
    template-tags:
    - name: min_total
      display-name: Minimum total
      id: 5b0c2f0e-6a3d-4c1f-9e57-2d8a4b7c9f10
      type: number
      default: 100
visualization_settings: {}
serdes/meta:
- model: Card
{% endraw %}
```

## Further reading

- [Query builder](./query-builder/editor.md)
- [SQL editor](./native-editor/writing-sql.md)
- [Visualization overview](./visualizations/visualizing-results.md)
- [Introduction to dashboards](../dashboards/introduction.md)
- [Collections](../exploration-and-organization/collections.md)
