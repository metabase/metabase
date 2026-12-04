---
title: Questions overview
summary: Ask questions with the query builder, SQL, or the Metrics Explorer, then visualize, export, and share the results with alerts.
redirect_from:
  - /docs/latest/questions
---

# Questions overview

Questions are queries plus their visualization. You can ask questions using Metabase's graphical query builder, or create a native/SQL query.

## [Question introduction](./introduction.md)

Questions are the basic building blocks of Metabase.

## Query builder

### [The query editor](./query-builder/editor.md)

An introduction to Metabase's graphical query builder.

### [Custom expressions](./query-builder/expressions.md)

Custom expressions, like spreadsheet formulas, are tools you can use in the graphical query builder to ask more complicated questions.

### [List of expressions](./query-builder/expressions-list.md)

A list of the aggregations and functions available in the graphical query builder.

### [Joining data](./query-builder/join.md)

You can join data to combine your current data with another table, or even with a saved question.

## Native query editor

Also known as the SQL editor (we say native because you can also query databases that don't use SQL, like MongoDB).

### [Introduction to the native query editor](./native-editor/writing-sql.md)

Write native code (like SQL) to query your data source.

### [SQL templates](./native-editor/sql-parameters.md)

Pass parameters into variables in your SQL templates.

### [Field filters](./native-editor/field-filters.md)

Create smart filter widgets by connecting field filter variables to fields in your database.

### [Basic SQL parameters](./native-editor/basic-sql-parameters.md)

Learn the basics of using parameters in SQL queries.

### [Optional variables](./native-editor/optional-variables.md)

Use brackets to create parameters that can be left empty in your queries.

### [Time grouping parameters](./native-editor/time-grouping-parameters.md)

Group your data by time periods using parameters in native queries.

### [Filter widgets](./native-editor/filter-widgets.md)

Configure filter widgets connected to variables in your native queries.

### [Referencing saved questions in queries](./native-editor/referencing-saved-questions-in-queries.md)

Use saved questions as data sources in your native queries.

### [Snippets](./native-editor/snippets.md)

Reuse and share bits of SQL.

## [Metrics Explorer](./metrics-explorer.md)

Explore metrics and measures across dimensions, compare them side by side, and drill into the data — without building a question from scratch.

## Sharing results

There are many different ways to share the results of questions. To share the results of a dashboard, see [Dashboard subscriptions](../dashboards/subscriptions.md).

### [Visualizing results](./visualizations/visualizing-results.md)

Choose from a variety of visualization types.

### [Alerts](./alerts.md)

Get results via email or Slack, either on a schedule, or only when something interesting happens.

### [Exporting](./exporting-results.md)

The different ways you can export the results of questions and dashboards.

### [Visualization settings](./visualizations/visualization-settings/formatting.md)

Settings that many charts share: [formatting](./visualizations/visualization-settings/formatting.md), [axes](./visualizations/visualization-settings/axes.md), [legends](./visualizations/visualization-settings/legend.md), [series](./visualizations/visualization-settings/series.md), [goal lines](./visualizations/visualization-settings/goal-lines.md), [trend lines](./visualizations/visualization-settings/trend-lines.md), and [tooltips](./visualizations/visualization-settings/tooltips.md).
