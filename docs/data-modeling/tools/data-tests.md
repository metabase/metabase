---
title: Data tests
summary: Check that metrics, segments, measures, and data actions return what you expect by running them on test data instead of your real tables.
---

# Data tests

{% include plans-blockquote.html feature="Data tests" is_plural=true %}

A data test checks that a metric, segment, measure, or data action returns what you expect. Each test has inputs and checks. The inputs are a few rows of test data that stand in for your real tables, and the checks describe the result you expect from those rows.

For example, say your team's **Large orders** segment keeps orders with a total over 100. A test can give the segment four orders, with totals of 50, 100, 150, and none, and check that the segment keeps only the order with a total of 150. If someone later changes the filter to "100 or more," the test fails, and you find out before your dashboards start counting the wrong orders.

You [create data tests with an AI coding agent](#create-data-tests-with-an-ai-coding-agent) and the Metabase CLI. In Metabase, you can see the tests, run them, and check their results.

## What you can test

| Item                                                            | Where to find its tests                                                         | What a test checks                                          |
| --------------------------------------------------------------- | ------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| [Metric](../semantic-layer/metrics.md)                          | _Data Studio > Semantic layer >_ the metric _> Tests_                           | The rows the metric's query returns.                        |
| [Segment](../semantic-layer/segments.md)                        | _Data Studio > Connected data >_ the table _> Segments >_ the segment _> Tests_ | The rows the segment matches.                               |
| [Measure](../semantic-layer/measures.md)                        | _Data Studio > Connected data >_ the table _> Measures >_ the measure _> Tests_ | The value the measure computes, in a column named `result`. |
| [Data action](../data-actions.md#create-a-data-action-with-sql) | _Data Studio > Data actions >_ the action _> Tests_                             | The test tables after the action runs.                      |
| [Transform](../transforms/tests.md)                             | _Data Studio > Data transformation >_ the transform _> Tests_                   | The table the transform produces.                           |

You can also test questions and models with the [Metabase CLI](../../installation-and-operation/metabase-cli.md), but questions and models don't have a **Tests** tab.

Segments and measures on [published tables](../semantic-layer/published-tables.md) also have a **Tests** tab when you open the segment or measure from **Semantic layer**.

Only data actions that you create with SQL have tests. Data actions that change one row of a table don't have a **Tests** tab.

## Create data tests with an AI coding agent

Data tests are designed to be written by an AI coding agent. In Metabase, you can see and run data tests, but you can't create or edit them.

To create a test:

1. Install the [Metabase CLI](../../installation-and-operation/metabase-cli.md).
2. Add the [metabase-cli skill](../../installation-and-operation/metabase-cli.md#the-metabase-cli-skill) to your coding agent. The skill points the agent to the CLI's own skills for planning and writing data tests.
3. Describe what the item should return, and ask the agent to write a test, run the test, and fix the test until it passes.

For example, here's a prompt for a segment named **Large orders** that keeps orders with a **Total** over 100:

> Write a test for the Large orders segment. Check that the segment keeps orders
> with a total over 100, and leaves out orders with a total of exactly 100,
> under 100, or empty. Run the test and fix the test until it passes.

You can also add tests to the Git repository that [Remote Sync](../semantic-layer/remote-sync.md) syncs with.

## What a data test looks like

Behind the scenes, a test is a JSON document that the CLI sends to Metabase. To check what an agent wrote, you can read any test's JSON:

```sh
mb test get --id segment-test:YOUR_TEST_ID --full --json
```

To find the IDs of an item's tests, run `mb test list --id segment:YOUR_SEGMENT_ID`.

Here's a small test, on a PostgreSQL database, for the **Large orders** segment. The segment keeps the orders in the **Orders** table with a **Total** over 100:

```json
{
  "name": "keeps only orders over 100",
  "inputs": [
    {
      "table": { "schema": "public", "name": "orders" },
      "format": "rows",
      "columns": [
        { "name": "id", "cast_type": "INTEGER" },
        { "name": "total", "cast_type": "DOUBLE PRECISION" }
      ],
      "rows": [
        { "id": 1, "total": 50 },
        { "id": 2, "total": 150 },
        { "id": 3, "total": 100 },
        { "id": 4, "total": null }
      ]
    }
  ],
  "expectations": [
    {
      "type": "equals",
      "name": "only order 2",
      "format": "rows",
      "columns": [{ "name": "id", "cast_type": "INTEGER" }],
      "rows": [{ "id": 2 }]
    }
  ]
}
```

- **`inputs`**: The test needs an input for every table that the segment reads, which here is just the **Orders** table. `rows` is the test data, and `columns` lists the columns that the segment's filter reads, plus any column that a check reads. If the filter reads a column of another table through a foreign key, the test also needs an input for that table, with all of that table's columns. `cast_type` is the SQL type that Metabase casts each value to. The type names depend on your database. For example, PostgreSQL uses `DOUBLE PRECISION`, and MySQL uses `DOUBLE`.
- **`expectations`**: This test has one check. The check requires the segment to keep only order 2, and compares only the `id` column. A check can also be a SQL query that must return no rows, like {% raw %}`SELECT * FROM {{output}} WHERE total <= 100`{% endraw %}, where {% raw %}`{{output}}`{% endraw %} stands for the rows that the segment keeps.

When the test runs, Metabase loads the input rows into temporary tables, runs the segment's filter on the temporary tables in place of the **Orders** table, and compares the result with each check. When an agent writes a test, the agent picks the rows and works out the expected result. Check that the expected rows match what the item should return.

Usually, your AI agent creates and runs tests for you, with the commands below. To create and run this test yourself, save the JSON as `test.json`, and create the test. The CLI replies with the new test's ID, like `Created segment-test:12`:

```sh
mb test create --id segment:YOUR_SEGMENT_ID --file test.json
```

Then run the test:

```sh
mb test run --id segment-test:YOUR_TEST_ID
```

If a test is missing an input or a column, Metabase refuses the test and names the tables or columns. To see every field a test can have, run `mb schema test create`.

## Test relative dates with a fixed current time

If an item filters on relative dates, like "last 30 days," the rows the item keeps change as time passes, so a test that passes today can fail next month. To keep the result the same on every run, a test can set the current time that the item reads, in the test's `now` field:

```json
"now": "2026-12-01T00:00:00Z"
```

With this `now`, "last 30 days" counts back from December 1, 2026, whenever the test runs. The test's **Overview** tab shows the time under **Current time**.

`now` is a date and time with a timezone offset, between 1970 and 2038. `now` applies only to the item's own query. SQL in the test itself, in an input or a check, reads the database's real current time.

A test can't set `now` on an item written in SQL, or built on a question written in SQL. Data action tests don't have a `now`.

## Reuse test data with test fixtures

A test fixture is a saved set of test data, with columns and rows, that many tests can use as an input. If several tests need the same rows, put the rows in a fixture. Then you can change the rows in one place.

To see your fixtures, go to _Data Studio > Test fixtures_. Click a fixture to see the fixture's **Rows**, and the tests that use the fixture on the **Used by** tab. To download a fixture, click **Export** and select **CSV file** or **JSON file**.

You can't create or edit fixtures in Metabase. To create a fixture, run `mb test-fixture create`, or add the fixture to the Git repository that [Remote Sync](../semantic-layer/remote-sync.md) syncs with. To see the fields a fixture has, run `mb schema test-fixture create`.

To use a fixture in a test, set the input's `format` to `fixture`, and set `fixture_id` to the fixture's **Entity ID**. The **Entity ID** is on the fixture's page. An input that uses a fixture doesn't have `columns` or `rows`:

```json
{
  "table": { "schema": "public", "name": "orders" },
  "format": "fixture",
  "fixture_id": "YOUR_FIXTURE_ENTITY_ID"
}
```

## Data action tests can still change real data

When a test runs a data action, the action's SQL runs on the database's main connection, and reads and writes the test data in place of the tables that the SQL names. The checks then read the test tables, and Metabase rolls back the run.

> **If the main connection's login can write to your tables, a test can change your real data.** Metabase points the action's SQL at the test tables by rewriting the table names in the SQL. If the rewrite misses a table name, the SQL changes the real table, and a rollback doesn't undo everything that SQL can do. Before you run a test on a data action, make sure the main connection's login can't insert, update, or delete rows in your tables. See [Prerequisites and permissions for data tests](#prerequisites-and-permissions-for-data-tests).

The test tables don't have the keys, constraints, defaults, or triggers of the tables they stand in for, so a test can pass for SQL that fails on your real tables, or fail for SQL that works there. A [persisted model](../models/model-persistence.md) that the action's SQL uses runs the model's query, instead of reading the model's cached table.

## Parameters in data action tests

If the action's SQL has parameters, the test's **Parameters** section lists the values that the action runs with. A parameter that the test leaves out takes the parameter's default value.

## Run a data test

To run a test:

1. Open the item's **Tests** tab.
2. Click the test's name.
3. On the test's **Overview** tab, click **Run now**.

You can also run a test from the **Tests** tab: click the three-dot menu (**...**) next to the test and select **Run test**.

A run can end as **Passed**, **Failed**, **Error**, or **Timeout**. The statuses mean the same thing as for [transform tests](../transforms/tests.md#run-a-test).

## See the result of a run

To see the runs of a test, open the test and click the **Runs** tab. You can filter the runs by **Status**, and by when they started and ended.

Click a run to see when it started and ended, its status, who ran it, and its **Result**. For each check, the result shows the **Unexpected** rows that the check didn't expect, and the **Missing** rows that the check expected but didn't get. Metabase shortens long text values in the result, so two values that look the same can still differ.

By default, Metabase keeps the result of a run for 30 days, and keeps a run in the list for 180 days. Metabase always keeps the newest run of each test. When a run has no stored result, its page says **This run has no stored result**.

A run's result can hold rows that your data permissions would otherwise hide, so only these people can see the result:

- **Admins**, for every run.
- **The person who started the run**, as long as they can still run the test, and have [Can view](../../permissions/data.md#can-view-data-permission) data permission on the item's database, with no row and column security or impersonation.

Everyone else sees the run, but not its result.

## Prerequisites and permissions for data tests

Data tests work on the same databases as [transform tests](../transforms/tests.md#prerequisites-and-permissions). Like transform tests, data tests run on the database's main connection. The main connection's login needs the [minimum database privileges](../../databases/users-roles-privileges.md#minimum-database-privileges), plus the privilege to create temporary tables. We recommend a login that can't insert, update, or delete rows in your tables, because a test's inputs and checks can run SQL as that login. To test a data action, the action's database also needs [data actions turned on](../data-actions.md#turn-on-data-actions-for-a-database).

Data tests are part of [Data Studio](../data-studio.md), so only admins and members of the [Data Analysts](../../people-and-groups/managing.md#data-analysts) group can see and run them. A member of the Data Analysts group also needs to be able to see the item to see its tests.

To run a test, you need permission to query the data that the item uses, and native query permission on the item's database (the [Query builder and native](../../permissions/data.md#query-builder-and-native-create-queries-permission) create queries permission). To run a test on a data action, you also need to be able to see every question that the action's SQL uses.

You can't run tests on a database where your group has [Impersonated](../../permissions/impersonation.md) view data permission. You can't run a test of an item that's archived or in the trash.

## Further reading

- [Transform tests](../transforms/tests.md)
- [Metabase CLI](../../installation-and-operation/metabase-cli.md)
- [Remote Sync](../semantic-layer/remote-sync.md)
