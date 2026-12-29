---
title: Tests
summary: Check that transforms, metrics, segments, measures, and data actions return what you expect by running them on test data instead of your real tables.
redirect_from:
  - /docs/latest/data-modeling/transforms/tests
---

# Tests

{% include plans-blockquote.html feature="Tests" is_plural=true %}

Each test has inputs and checks. The inputs are a few rows of test data that stand in for your real tables, and the checks describe the result you expect from those rows.

![A segment's test, with the test data under Inputs and the rows that the segment should keep under Output](https://cdn.metabase.com/docs/b9664279ab6c6d14bd023e05826c3f00d6e8be0d32513cc6cb15ba7beb0a3996/segment-test.png)

For example, you could have a **Large orders** [segment](../semantic-layer/segments.md) that keeps orders with a total over 100. A test can give the segment four orders, with totals of 50, 100, 150, and none, and check that the segment keeps only the order with a total of 150. If someone later changes the filter in the segment definition to "100 or more," the test fails, and you find out before your dashboards start counting the wrong orders.

Tests are especially useful for [transforms](../transforms/transforms-overview.md). If you [run your tests in CI](#run-tests-in-ci), a test can catch a transform change that breaks something before the change is merged, so a scheduled job doesn't write wrong data to your warehouse.

You [create tests with an AI coding agent](#create-tests-with-an-ai-coding-agent) and the [Metabase CLI](../../installation-and-operation/metabase-cli.md). In Metabase, you can see the tests, run them, and check their results.

## What you can test

| Entity                                                            | Where to find its tests                                                         | What a test checks                                          |
| ----------------------------------------------------------------- | ------------------------------------------------------------------------------- | ----------------------------------------------------------- |
| [Transform](../transforms/transforms-overview.md)\*               | _Data Studio > Data transformation >_ the transform _> Tests_                   | The table the transform produces.                           |
| [Metric](../semantic-layer/metrics.md)                            | _Data Studio > Semantic layer >_ the metric _> Tests_                           | The rows the metric's query returns.                        |
| [Segment](../semantic-layer/segments.md)                          | _Data Studio > Connected data >_ the table _> Segments >_ the segment _> Tests_ | The rows the segment matches.                               |
| [Measure](../semantic-layer/measures.md)                          | _Data Studio > Connected data >_ the table _> Measures >_ the measure _> Tests_ | The value the measure computes, in a column named `result`. |
| [Data action](../data-actions.md#create-a-data-action-with-sql)\* | _Data Studio > Data actions >_ the action _> Tests_                             | The test tables after the action runs.                      |

\*Only [query-based transforms](../transforms/query.md) have tests. [Python transforms](../transforms/python.md) don't. Only data actions that you create with SQL have tests. Data actions that change one row of a table don't have a **Tests** tab.

Segments and measures on [published tables](../semantic-layer/published-tables.md) also have a **Tests** tab when you open the segment or measure from **Semantic layer**.

You can also test questions and models with the [Metabase CLI](../../installation-and-operation/metabase-cli.md), but questions and models don't have a **Tests** tab.

To see which entities have tests, use [`mb test coverage`](../../cli/test.md#mb-test-coverage). For example, `mb test coverage --id data-app:YOUR_APP_ID` lists the questions, models, metrics, transforms, segments, measures, and data actions that a [data app](../../data-apps/start.md) depends on, with their tests and the status of each test's latest run. `mb test coverage` works for dashboards and other entities too.

Data apps also have their own tests, which check the app's pages and components. See [Test the app](../../data-apps/build.md#test-the-app).

## Create tests with an AI coding agent

Tests are designed to be written by an AI coding agent. In Metabase, you can see and run tests, but you can't create or edit them.

To create a test:

1. Install the [Metabase CLI](../../installation-and-operation/metabase-cli.md).
2. Add the [metabase-cli skill](../../installation-and-operation/metabase-cli.md#the-metabase-cli-skill) to your coding agent. The skill points the agent to the CLI's own skills for planning and writing tests.
3. Describe what the entity should return, and ask the agent to write a test, run the test, and fix the test until it passes.

For example, here's a prompt for a segment named **Large orders** that keeps orders with a **Total** over 100:

> Write a test for the Large orders segment. Check that the segment keeps orders
> with a total over 100, and leaves out orders with a total of exactly 100,
> under 100, or empty. Run the test and fix the test until it passes.

And here's a more detailed prompt for a new transform on an **Orders** table that has a **Discount** column:

> Write a new transform for the Orders table in the Warehouse database
> that keeps only orders with a positive discount. Add a test to
> check that only orders with a discount are returned, and that all
> of them are in the result. Also add tests for any edge cases that apply.
> Add the transform to a new folder called "Warehouse." Run the test and iterate
> if necessary until the tests pass.

To review what the agent wrote, open the entity's **Tests** tab in Data Studio, and click the test's name. For the transform, the **Inputs** section shows the test data the agent generated:

![Input Orders table generated by the example prompt above](https://cdn.metabase.com/docs/d688b5f4b5a18d585d52bc58d5a9b7c5047927cc77caafc1f9c06a389953f4d0/transform-test-inputs.png)

The **Output** section lists the checks, along with the rows or queries each check uses:

![Expected test outputs and queries generated by the example prompt above](https://cdn.metabase.com/docs/cc7079a016d0abcfe2802f56deec1cfe4fc052a6bf5b5d4dcc20c90472caac6a/transform-test-outputs.png)

## Run a test

You can run a test manually in Metabase or ask your AI agent to run it. To run tests automatically, see [Run tests in CI](#run-tests-in-ci).

To run a test in Metabase:

1. Open the entity's **Tests** tab. For example, for a transform, go to _Data Studio > Data transformation_, open the transform, and click the **Tests** tab.
2. Click the test's name.
3. On the test's **Overview** tab, click **Run now**.

You can also run a test from the **Tests** tab: click the three-dot menu (**...**) next to the test and select **Run test**.

To run a test with the CLI, use [`mb test run`](../../cli/test.md#mb-test-run) with the test's ID. To find the IDs of an entity's tests, use [`mb test list`](../../cli/test.md#mb-test-list) with the entity's type and ID. The types are `transform`, `card` (for questions, models, and metrics), `segment`, `measure`, and `action`. For example:

```sh
mb test list --id transform:YOUR_TRANSFORM_ID
mb test run --id transform-test:YOUR_TEST_ID
```

`mb test run` waits up to 30 seconds for the run. For a slower test, add `--timeout` with a time in milliseconds, like `--timeout 300000` for five minutes.

A test run can end with one of these statuses:

- **Passed**: every check passed.
- **Failed**: at least one check didn't pass, including a check that couldn't run, for example because the check's SQL query has a mistake.
- **Error**: the test itself couldn't finish, for example because the database couldn't load the test data or run the entity's query.
- **Timeout**: the run took too long and Metabase stopped it.

A failed test doesn't stop anything else: you can still change the entity, and transforms and their jobs keep running. To block a change that breaks a test, [run your tests in CI](#run-tests-in-ci).

## See the test runs

To see a runs of an entity's tests, open the entity, switch to **Tests**, then click **Runs**.

![The Runs tab of a transform test, with a row for each run that shows when the run started and ended and its status, and filters for the status and the start and end times](https://cdn.metabase.com/docs/057a62ccb69af0b9f7852cf24c08abb9d10f268ad7d078a8f5ef4b7391cf482d/transform-test-runs.png)

Click a run to see its **Result**: for each check, the **Unexpected** rows that the check didn't expect, and the **Missing** rows that the check expected but didn't get. Metabase shortens long text values in the result, so two values that look the same can still differ.

You can also ask your AI agent to list all runs, or use the CLI. To list runs with the CLI, use [`mb test runs`](../../cli/test.md#mb-test-runs) with a test's ID, or with a type of test to list the runs of every test of that type. The types are `transform`, `card` (for questions, models, and metrics), `segment`, `measure`, and `action`. For example:

```sh
mb test runs --id transform-test:YOUR_TEST_ID
mb test runs --type transform --statuses failed,error
```

To see a run's result, use [`mb test get-run`](../../cli/test.md#mb-test-get-run) with the run's ID from that list.

Metabase keeps a run's result for 30 days, and the run itself for 180 days.

A result can hold rows that your data permissions would otherwise hide, so only admins and the person who started the run can see it. The person who started the run also needs to still be able to run the test, and to have [Can view](../../permissions/data.md#can-view-data-permission) data permission on the entity's database, with no row and column security or impersonation.

## Run tests in CI

Tests don't run on their own, so to catch a change that breaks a test before the change reaches production, run your tests in CI. The [Metabase CLI](../../installation-and-operation/metabase-cli.md) exits with code 1 when a test doesn't pass, so a failing test fails the CI job, and you can block the merge.

To run a single test, use [`mb test run`](../../cli/test.md#mb-test-run):

```sh
mb test run --id transform-test:YOUR_TEST_ID
```

To run a [test suite](#test-suites), use [`mb test-suite run`](../../cli/test-suite.md#mb-test-suite-run):

```sh
mb test-suite run --id YOUR_SUITE_ID --timeout 300000
```

The `--timeout` is in milliseconds, and covers the whole suite. The default is 30 seconds, so set a longer timeout if your suite takes longer to run.

### Test a branch before merging

If you use [Git integration](../semantic-layer/git-integration.md), your tests are saved in your Git repository along with the entities they test. In CI, [`mb ci run`](../../cli/ci.md#mb-ci-run) tests a branch before you merge it. `mb ci run` runs the tests of all the entities that were changed on the branch, using the branch's content as you pushed it, and checks your content for broken references. To set up the CI job, see [Check a branch before merging](../../cli/guides/common-tasks.md#check-a-branch-before-merging).

### Run every test

To run every test in a Metabase, use [`mb ci run --all`](../../cli/ci.md#mb-ci-run). For example, you can run every test on a schedule to catch changes that people make directly in Metabase, outside Git. Use an [API key](../../authentication/api-keys.md) in the Administrators group, because only admins can check content for broken references. Here's a GitHub Actions workflow that runs every test each night:

```yaml
{% raw %}
name: Metabase tests
on:
  schedule:
    - cron: "0 6 * * *"
jobs:
  test:
    runs-on: ubuntu-latest
    steps:
      - uses: actions/setup-node@v4
        with:
          node-version: 20
      - run: npm install -g @metabase/cli
      - run: mb ci run --all --format text --no-run-log
        env:
          MB_URL: ${{ secrets.MB_URL }}
          MB_API_KEY: ${{ secrets.MB_API_KEY }}
{% endraw %}
```

## How a test works

Your AI agent will handle writing tests for you, but if you're interested how things work under hood, or want to direct your AI agent to write a specific kind of test, here's the gist:

### Components of a test

A test has two components: inputs and expectations. Expectations are also called checks.

A data action test can also have parameters. If the action's SQL has parameters, the test's **Parameters** section lists the values that the action runs with. A parameter that the test leaves out takes the parameter's default value.

#### Inputs

Inputs are the test data that Metabase swaps in place of your real tables and runs the entity (like a segment) against.

For example, to test the **Large orders** segment, an input can stand in for the **Orders** table with a few orders: one with a total of 50, one of exactly 100, one of 150, and one with no total.

A test needs an input for every table that the entity reads or changes. For example, if a segment on the **Orders** table filters on a column of the **Products** table through a foreign key, the test needs an input for **Orders** and an input for **Products**. The input for **Products** needs all of the table's columns (not just the one referenced in the segment)

You can specify input data in one of three ways:

- **Rows**: Explicit values for rows/columns in the input test tables. This is a good choice when edge cases matter, like a total of exactly 100.
- **SQL**: A query that returns the test data. The query reads your real tables. For example, an input for Orders can use `SELECT * FROM public.orders LIMIT 10` to take ten real orders. Test data from your real tables can change, so a test can start to fail because your data changed, not the entity.
- **Test fixture**: A [test fixture](#test-fixtures) that holds the rows. Use a fixture when several tests need the same rows.

An input with rows or a fixture must have every column that the entity reads from its table. If a test is missing an input or a column, Metabase refuses the test and names what's missing.

Metabase only checks columns that it can trace to a single table. For example, Metabase doesn't check columns that a transform's query reads only with `SELECT *`, or a column in a join when more than one of the joined tables has a column with that name.

#### Expectations

**Expectations** describe the result that you expect when the entity (like a segment or transform) runs on the inputs. A test can have more than one expectation, and the test passes only when every expectation passes.

For example, you can have a transform that cleans up a **Customers** table: it drops customers without an email, and lowercases the rest of the emails. A test for the transform can have two expectations. One expects no customer without an email in the output, and the other expects no email with uppercase letters. If someone later removes the lowercasing from the transform, the first expectation still passes, but the second one fails, so the test fails.

What the output is depends on the entity:

| Entity      | The output                                                                                                                      |
| ----------- | ------------------------------------------------------------------------------------------------------------------------------- |
| Transform   | The table that the transform writes.                                                                                            |
| Metric      | The rows that the metric's query returns. The metric's value is in a column named after its aggregation, like `sum` or `count`. |
| Segment     | The rows that the segment keeps.                                                                                                |
| Measure     | One row with one column, `result`, that holds the value the measure computes.                                                   |
| Data action | No output. Expectations are SQL queries that read the test tables after the action runs.                                        |

When the test runs, Metabase swaps in the test's inputs for the tables that the entity reads or changes. For a transform, Metabase also swaps in the test's output for the transform's target table. For a data action, the action's SQL changes the inputs, so an expectation's query reads the inputs as they are after the action runs. An expectation's query can read only the output and the tables that the test has inputs for. Metabase refuses a test whose expectation reads any other table.

There are two kinds of expectations:

- **Expected rows**: The entity's output must hold exactly the rows that you list, duplicates included, or the rows that a SQL query returns. Metabase will only compare the columns that you list, so the expectation won't catch extra columns in the output. A data action has no output, so a data action's test can't use expected rows.

- **Unwanted rows**: A SQL query that looks for rows that shouldn't be in the output. The expectation passes when the query finds none. For example, {% raw %}`SELECT * FROM {{output}} WHERE total <= 100`{% endraw %} looks for orders that the **Large orders** segment shouldn't keep.

### Test representation

Behind the scenes, a test is a JSON document that the CLI sends to Metabase. To check what an agent wrote, you can read any test's JSON with [`mb test get`](../../cli/test.md#mb-test-get):

```sh
mb test get --id segment-test:YOUR_TEST_ID --full --json
```

To find the IDs of an entity's tests, use [`mb test list`](../../cli/test.md#mb-test-list), like `mb test list --id segment:YOUR_SEGMENT_ID` (replace `segment` with your entity type).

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

- **`inputs`**: Each test has one input, for the **Orders** table. `columns` lists the columns that the entity reads, plus any column that an expectation reads. `cast_type` is the SQL type that Metabase casts each value to. The type names depend on your database. For example, PostgreSQL uses `DOUBLE PRECISION`, and MySQL uses `DOUBLE`.
- **`expectations`**: An expected rows expectation has `"type": "equals"`. The segment's test requires the segment to keep only order 2.

When an agent writes a test, the agent picks the rows and works out the expected result. Check that the expected rows match what the entity should return.

### How a test runs

When the test runs, Metabase loads the inputs into temporary tables, and runs the entity (like a segment or a transform) on those temporary tables in place of your real tables. Then Metabase runs each expectation, and drops the temporary tables.

A transform's test writes the transform's output to a temporary table too. A test of a data action runs in a transaction, and Metabase rolls the transaction back at the end. The temporary tables don't have the keys, constraints, defaults, or triggers of the tables they stand in for, so a data action test can pass for SQL that fails on your real tables, or fail for SQL that works there. A [persisted model](../models/model-persistence.md) that the action's SQL uses runs the model's query, instead of reading the model's cached table.

Usually, your AI agent creates and runs tests for you. To create and run a test yourself, save the JSON as `test.json`, and create the test with [`mb test create`](../../cli/test.md#mb-test-create).

```sh
mb test create --id segment:YOUR_SEGMENT_ID --file test.json
```

The CLI replies with the new test's ID, like `Created segment-test:12`.

Then run the test:

```sh
mb test run --id segment-test:YOUR_TEST_ID
```

### Test relative dates

If an entity filters on relative dates, like "last 30 days," the rows the entity keeps change as time passes, so a test that passes today can fail next month. To keep the result the same on every run, a test can set the current time that the entity reads, in the test's `now` field:

```json
"now": "2026-12-01T00:00:00Z"
```

With this `now`, "last 30 days" counts back from December 1, 2026, whenever the test runs. The test's **Overview** tab shows the time under **Current time**.

`now` is a date and time with a timezone offset, between 1970 and 2038. `now` applies only to the entity's own query. SQL in the test itself, in an input or a check, reads the database's real current time.

A test can't set `now` on an entity written in SQL, like a SQL transform, or on an entity built on a question written in SQL. Data action tests don't have a `now`.

For an entity written in SQL, make the test data relative to the current time instead. An input's SQL reads the database's current time, like the entity does, so the input can build its dates from the current time. For example, on PostgreSQL:

```sql
SELECT 1 AS id, CURRENT_DATE - INTERVAL '5 days' AS created_at
UNION ALL
SELECT 2 AS id, CURRENT_DATE - INTERVAL '45 days' AS created_at
```

For a transform that keeps the orders from the last 30 days, order 1 is always 5 days old, and order 2 is always 45 days old, so the test gives the same result whenever it runs.

## Test suites

A test suite is a list of tests that run together, in order. For example, a suite can hold the tests of every transform and segment that a dashboard depends on, so you can check all of them with one click.

To see your suites, go to _Data Studio > Tools > Tests_. The **Suites** tab lists each suite with its number of tests, its last run, and the status of that run. Click a suite to see its tests on the **Overview** tab. **Last result** is each test's result from the suite's last run, so it doesn't change when you run a test on its own.

To run a suite, open the suite and click **Run now**. Metabase runs each test in the suite on the test's own test data. The suite run passes only when every test passes.

In a suite, a test's result can be **Passed**, **Failed**, or **Error**, like when you [run the test on its own](#run-a-test), or one of these:

- **No access**: you don't have permission to run the test, so Metabase skipped it.
- **Missing**: the test, or the entity it tests, no longer exists, so Metabase skipped it.
- **Couldn't run**: Metabase refused to run the test, for example because an input is missing a column.

If a suite has data action tests, read about [the risks of data action tests](#prerequisites-and-permissions-for-tests) before you run the suite.

To see a suite's past runs, open the suite and click the **Runs** tab. Click a run to see the **Result** of each test in that run. To see why a test failed, click the test.

You can't create or edit suites in Metabase. To create and change suites, use the [`mb test-suite`](../../cli/test-suite.md) commands or [Git integration](../semantic-layer/git-integration.md), or ask your AI agent.

## Test fixtures

A test fixture is a saved set of test data, with columns and rows, that many tests can use as an input. Fixtures are useful when several tests need the same rows. Then you can change the rows in one place. For example, a segment's test and a transform's test can both read the same orders from a fixture.

A fixture doesn't name a table - one fixture can stand in for different tables in different tests.

To see your fixtures, go to _Data Studio > Tools > Tests_, and click the **Fixtures** tab. Click a fixture to see the fixture's **Rows**, and the tests that use the fixture on the **Used by** tab. To download a fixture, click **Export** and select **CSV file** or **JSON file**.

In a test's **Inputs** section, an input that uses a fixture shows the fixture's rows, the number of rows, and a link to the fixture.

You can't create or edit fixtures in Metabase. To create a fixture, run `mb test-fixture create`, or ask your AI agent to create one. To see the fields a fixture has, run `mb schema test-fixture create`.

AI agents usually write the rows into each test, and don't create a fixture unless you ask for one. For example:

> Put the orders rows from the Large orders test in a test fixture, and use the
> fixture in that test and in the discount transform's test.

To use a fixture in a test, set the input's `format` to `fixture`, and set `fixture_id` to the fixture's **Entity ID**. The **Entity ID** is on the fixture's page. An input that uses a fixture doesn't have `columns` or `rows`:

```json
{
  "table": { "schema": "public", "name": "orders" },
  "format": "fixture",
  "fixture_id": "YOUR_FIXTURE_ENTITY_ID"
}
```

When you change a fixture, [`mb ci run`](#run-tests-in-ci) runs every test that reads the fixture.

## Prerequisites and permissions for tests

Tests are supported on a subset of [databases that support transforms](../transforms/transforms-overview.md#databases-that-support-transforms): ClickHouse, MotherDuck, MySQL/MariaDB, PostgreSQL, Redshift, and SQL Server.

Tests run on the database's main connection. The main connection's login needs the [minimum database privileges](../../databases/users-roles-privileges.md#minimum-database-privileges), plus the privilege to create temporary tables. We recommend a login that can't insert, update, or delete rows in your tables, because a test's inputs and checks can run SQL as that login. This matters most for data action tests: Metabase points the action's SQL at the test's inputs by rewriting the table names in the SQL. In rare cases, like a table that the SQL uses inside a function, the rewrite can miss a table, and the action changes the real table. Metabase rolls back the test when it ends, but a rollback can't undo every change. To test a data action, the action's database also needs [data actions turned on](../data-actions.md#turn-on-data-actions-for-a-database).

You can't run tests on a database that uses [database routing](../../databases/database-routing.md), or on a database where your group has [Impersonated](../../permissions/impersonation.md) view data permission. You can't run a test of an entity that's archived or in the trash.

Tests are part of [Data Studio](../data-studio.md), so only admins and members of the [Data Analysts](../../people-and-groups/managing.md#data-analysts) group can see and run them. A member of the Data Analysts group also needs to be able to see the entity to see its tests.

Tests send their inputs and checks to the entity's database as SQL, so running and creating tests needs native query permission on that database (the [Query builder and native](../../permissions/data.md#query-builder-and-native-create-queries-permission) create queries permission). Each kind of entity also has its own permissions:

- **Transform tests** follow the permissions of the transform. To see a transform's tests, you need to be able to see the transform. To run or create a test, you need to be able to run the transform. To change a test's inputs or checks, you need to be able to edit the transform. See [Permissions for transforms](../transforms/transforms-overview.md#permissions-for-transforms).
- **Tests of metrics, segments, and measures** need permission to query the data that the entity uses.
- **Tests of data actions** also need you to be able to see every question that the action's SQL uses.

## Limitations

- **Tests run only when someone runs them.** Metabase doesn't run tests on a schedule, or when you change an entity. You can run tests manually from Metabase, ask your AI agent to run them (for example, tell it "After you change the segment, run its tests."), or [run tests in CI](#run-tests-in-ci).
- **A failed test doesn't block anything.** If a test failes, you can still change the entity, and transforms and their jobs keep running. Metabase doesn't send a notification when a test fails. To block a change that breaks a test, [run your tests in CI](#run-tests-in-ci).
- **You can't create or edit tests in Metabase.** An [AI coding agent](#create-tests-with-an-ai-coding-agent) creates and edits them with the CLI's [`mb test create`](../../cli/test.md#mb-test-create) and [`mb test update`](../../cli/test.md#mb-test-update) commands, which you can also run yourself.
- **Some entities don't have tests.** Python transforms, and data actions that aren't written in SQL, can't be tested.
- **A test can't give a question a parameter value.** A question with a required parameter that has no default value can't be tested.
- **Test tables aren't copies of your tables.** They don't have the keys, constraints, defaults, or triggers of the tables they stand in for.
- **Metabase doesn't check every column.** Metabase checks that an input has the columns that the entity reads only when it can trace a column to a single table. An expected rows expectation compares only the columns that it lists, so it won't catch an extra column in the output.

## Further reading

- [Agent-driven development](../../ai/agent-driven-development.md)
- [Metabase CLI](../../installation-and-operation/metabase-cli.md)
- [`mb test` command reference](../../cli/test.md)
- [`mb ci` command reference](../../cli/ci.md)
- [Check a branch before merging with the CLI](../../cli/guides/common-tasks.md#check-a-branch-before-merging)
- [Git integration](../semantic-layer/git-integration.md)
- [Worktrees](../semantic-layer/worktrees.md)
- [Transforms overview](../transforms/transforms-overview.md)
- [Transform inspector](../transforms/inspector.md)
- [Test a data app](../../data-apps/build.md#test-the-app)
