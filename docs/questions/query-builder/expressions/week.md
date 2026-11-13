---
title: Week of year
description: In Metabase, you can group by week of year in the query builder, or extract the week of year from a date column using a custom expression. Metabase supports multiple algorithms for determining the first week of the year.
nav: false
---

# Week of year

Weeks of the year are numbered from 1 to 52, 53, or 54 (depending on how the first week of the year is determined). Metabase supports multiple algorithms for determining the first week of the year.

In the query builder, you can group summaries by week of year, or extract the week of year from a date column using a custom expression.

Grouping summaries by Week of year is useful when making period-over-period comparisons - for example, when comparing a metric from the first week this year to the metric from the first week in the previous year.

## Summarize by Week of year in the query builder

You can choose to group a metric by week of year in the query builder.

1. In the Summarize section, click on **Pick a column to group by** and select a date field:
2. Click on the dropdown with date granularity (for example, "by month") to the right of the field name;
3. In the popup with date granularity options, click **More...** to see additional options, and select **Week of year**.

The result will be summarized by week number (as opposed to week _dates_, like when you select the "by week" option):

![Summarize by week of year](https://cdn.metabase.com/docs/218bbed18d6139bc21d82a26e3083a2f0f4f0d017312683ee2008ac5fff12c80/summarize-by-week-of-year.png)

## How Metabase numbers weeks of the year

When you group by Week of year in the query builder, Metabase finds the first week that starts in the new year and calls it “week 1”. Any day before that week is part of the last week of the previous year (week 52 or 53).

Weeks start on the first day of the week set in [localization settings](../../../configuring-metabase/localization.md), which is Sunday by default. For example, if weeks start on Sunday, week 1 begins on the first Sunday of the year. If weeks start on Monday, week 1 begins on the first Monday of the year. Druid is an exception: it ignores the first day of the week setting and numbers weeks with its own rules.

Filters on Week of year use the same numbering, so a filter's name matches the week that the grouping returns. Druid is an exception: it numbers weeks of the year with its own rules.

### Using a different first week of the year

In the `week` custom expression, the `"Instance"` mode uses the same first day of the week as the Week of year grouping, but it counts the week that contains January 1 as week 1. When January 1 falls in the middle of a week, the `"Instance"` mode numbers every later week of that year one higher than the Week of year grouping.

The `week` custom expression provides three alternative algorithms for computing first week of the year. To use an alternative algorithm for summarizing, you can create a custom column that extracts the week number from a date column using the `week` expression, then group by that custom column.

## `week` custom expression

The `week` custom expression extracts the week of the year as an integer.

Syntax:

```
week(column, mode)
```

Examples:

```
week([Created At])
week([Created At], "US")
week([Created At], "Instance")
```

Where:

- `column` is the date column you want to extract the week number from.
- `mode` is optional and specifies the algorithm to use to determine the first week of the year. It can be one of the following:
  - `"ISO"` (default): the first week of the year is the week containing the first Thursday of the year. Weeks start on Monday. This is the ISO 8601 standard.
  - `"US"`: The first week of the year starts on January 1. Weeks start on Sundays. In most years, the first week will be a partial week.
  - `"Instance"`: The first week of the year starts on January 1. Weeks start on the day of the week specified in [localization settings](../../../configuring-metabase/localization.md), except on Druid, where weeks start on Monday. In most years, the first week will be a partial week.

Note that none of the three currently available modes match the first week algorithm used in summarizing by week of the year in the query builder.

### Comparing how different algorithms calculate the first and last weeks

- In the query builder when using **Group by Week of year**, with weeks starting on Sunday (the default):

  ![How the week numbers are calculated for Group by Week of year](https://cdn.metabase.com/docs/92e2ab0e695c32c435637051f1e45311574c19dcdc733c115439b0815c728a81/group-by-week-of-year.png)

- `week(column)` or `week(column, "ISO")`:

  ![How the week numbers are calculated by ISO](https://cdn.metabase.com/docs/9b761fdfac1a3824039a9321d6d19861566eb6249e42db74fd3d6818decf9e78/week-iso.png)

- `week(column, "US")`:

  ![How the week numbers are calculated by US method](https://cdn.metabase.com/docs/603b1430e1a32c3e77d85a3ad2a2198d42a78d165e78d9fb9d26fbb817b4d49e/week-us.png)

- `week(column, "Instance")` if the instance's first day of the week is Monday:

  ![How the week numbers are calculated by Instance method](https://cdn.metabase.com/docs/6ea760225913c9240102f6f3cab7957e28446160c701ee533d91f59630e4bb4c/week-instance.png)

## SQL

Different SQL databases have different approaches and functions for extracting week of the year. Some engines offer multiple functions for extracting week of the year and multiple algorithms for computing week of year using SQL. Refer to the documentation for your database.

Here's an incomplete list of example functions:

| Database | Example                                   | First week algorithm                                                                                                  |
| -------- | ----------------------------------------- | --------------------------------------------------------------------------------------------------------------------- |
| Postgres | `EXTRACT(WEEK FROM TIMESTAMP created_at)` | ISO algorithm                                                                                                         |
| MySQL    | `WEEKOFYEAR("2017-06-15")`                | The first day of the week is Monday and the first week of the year has more than 3 days. Alternative functions exist. |
| BigQuery | `EXTRACT(WEEK FROM DATE ticreated_at)`    | Weeks numbered from 0. Dates before the first Sunday of the year are in week 0. Alternative functions exist.        |
| Redshift | `DATE_PART(week, TIMESTAMP created_at)`   | ISO algorithm                                                                                                         |

## Further reading

- [Custom expressions](../expressions.md)
- [List of expressions](../expressions-list.md)
- [datetimeAdd](./datetimeadd.md)
- [datetimeDiff](./datetimediff.md)
- [Languages and localization](../../../configuring-metabase/localization.md)
