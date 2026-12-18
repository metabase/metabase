---
title: Transform tests
summary: Check that a query transform produces the output you expect by running it on test data instead of your real tables.
---

# Transform tests

{% include plans-blockquote.html feature="Transform tests" is_plural=true %}

_Data Studio > Data transformation > [transform name] > Tests_

A transform test runs your transform on test data you provide, then checks the output against what you expected. Your actual data tables aren't touched: Metabase loads the test data into temporary tables, swaps them in for the tables your transform reads, and drops them once the test is done.

Use transform tests to verify that your transforms work as expected, and to catch problems before a scheduled job writes wrong data to your warehouse.

## Prerequisites and permissions

Transform tests are supported on a subset of [databases that support transforms](./transforms-overview.md#databases-that-support-transforms): ClickHouse, MotherDuck, MySQL/MariaDB, PostgreSQL, Redshift, and SQL Server. You can test [query-based transforms](query.md), but not currently [Python transforms](python.md).

Tests run on the database's main connection. To keep tests from changing your real tables, an admin needs to set up the database's connections before anyone can save or run a test on it:

- **Add a [writable connection](../../databases/writable-connection.md)** that differs from the main connection, for example one that logs in as a different database user.
- **Connect the main connection with a read-only login.** The login can create temporary tables, but can't insert, update, or delete rows in any other table. Metabase checks the login's table privileges on databases where it can read them, like PostgreSQL and SQL Server. On other databases, like MySQL and ClickHouse, Metabase can't check, so make sure the login is read-only yourself.

If the database has no writable connection of its own, or Metabase finds that the main connection's login can change tables, Metabase refuses to save or run the test, and says why. You also can't test a transform on a database that uses [database routing](../../permissions/database-routing.md).

Transform tests are part of [Data Studio](../data-studio.md), so only admins and members of the [Data Analysts](../../people-and-groups/managing.md#data-analysts) group can see and run them. Transform tests also follow the permissions of the transform they belong to. To see a transform's tests, you need to be able to see the transform. See [Permissions for transforms](transforms-overview.md#permissions-for-transforms) for more.

Tests send their inputs and checks to the transform's database as SQL, so running, creating, and editing tests also needs native query permission on that database (the [Query builder and native](../../permissions/data.md#query-builder-and-native-create-queries-permission) create queries permission):

- **To run or create a test**, you need to be able to run the transform, and have native query permission on its database.
- **To change a test's inputs or checks**, you need to be able to edit the transform, and have native query permission on its database.

You can't run tests on a database where your group has [Impersonated](../../permissions/impersonation.md) view data permission.

## Write transform tests

Transform tests are designed to be created with an AI coding agent. To create a test:

1. Install the [Metabase CLI](../../installation-and-operation/metabase-cli.md).
2. Add the [`/metabase-cli` skill](../../installation-and-operation/metabase-cli.md#the-metabase-cli-skill) to your coding agent. The skill teaches the agent how to plan and write transform tests.
3. Prompt the coding agent to create a test by describing the conditions the transform's output should meet.

For example, here's a prompt for a transform on an **Orders** table that has a **Discount** column:

> Write a new transform for the Orders table in the Warehouse database
> that keeps only orders with a positive discount. Add a test to
> check that only orders with a discount are returned, and that all
> of them are in the result. Also add tests for any edge cases that apply.
> Add it to a new folder called "Warehouse." Run the test and iterate
> if necessary until the tests pass.

Using this prompt, the agent creates a transform that writes a table with the same columns as **Orders**, and a test with:

- **Input** data with **Discount** values like 0, 0.0001, -2, 80, and `null`, to cover edge cases.
- **Checks** for each condition the output should meet:
  - No order without a positive discount.
  - Every order with a positive discount is in the output, unchanged.
  - No order that isn't in the input.
  - Each order appears at most once.
  - The output has as many orders as the input has with a positive discount.

Agents don't produce the same result every time, so your test will probably look different.

To review the checks the agent wrote, go to your Metabase instance and navigate to **Data Studio > Data transformation > [your transform]**. Open the transform's **Tests** tab and click the test's name. The **Inputs** section shows the test data the agent generated:

![Input Orders table generated by the example prompt above](https://cdn.metabase.com/docs/d688b5f4b5a18d585d52bc58d5a9b7c5047927cc77caafc1f9c06a389953f4d0/transform-test-inputs.png)

The **Output** section lists the checks, along with the rows or queries each check uses:

![Expected test outputs and queries generated by the example prompt above](https://cdn.metabase.com/docs/cc7079a016d0abcfe2802f56deec1cfe4fc052a6bf5b5d4dcc20c90472caac6a/transform-test-outputs.png)

## Components of a test

Each test has a name, an optional description, inputs, and checks.

**Inputs** are the test data that stands in for the tables the transform reads. You can specify the data values, or use the results of a SQL query that runs against the transform's source database. An input is required for every table the transform reads, or the test won't run.

If you specify the data values, the input must include every column that the transform's query reads from the table that the input replaces. Metabase won't save or run a test whose input is missing one of those columns, and the error names the table and the missing columns. Metabase only checks columns that it can trace to a single table. For example, Metabase doesn't check columns that the query reads only with `SELECT *` or a column in a join when more than one of the joined tables has a column with that name.

For example, the input for the discount test shown above is a short list of orders with a range of **Discount** values, including zero, negative, and empty ones.

**Checks** describe the output you expect. A check can require the output to contain exactly the rows you list or the rows a query returns. Checks can also require a query against the output to return no rows.

For example, the check _no order without a positive discount_ is a query that selects every output row whose discount is zero, negative, or empty. If that query returns no rows, the check passes.

In a check's query, use the real names of your tables. When the test runs, Metabase swaps in the test's inputs for the tables that the transform reads, and the test's output for the table that the transform writes to.

A check for exact rows passes only if the output has the same rows, each the same number of times. The check compares only the columns that you list or that its query returns, so it won't catch unexpected extra columns in the output. Each of those columns must match the name of an output column, ignoring case. If the query computes a column, use `AS` to give it the name of the output column.

If a query returns values of a different type than the output column, the result depends on your database. To avoid surprises, cast the values to the output column's type.

## Run a test

To run a test:

1. In Data Studio, go to **Data transformation** and open the transform.
2. Click the **Tests** tab.
3. Click the test's name.
4. On the test's **Overview** tab, click **Run now**.

You can also run a test from the transform's **Tests** tab: click the **...** menu next to the test and select **Run test**.

A test run can end with one of these statuses:

- **Passed**: every check passed.
- **Failed**: at least one check didn't pass, including a check that couldn't run, for example because its SQL query has a mistake.
- **Error**: the test itself couldn't finish, for example because the database couldn't load the test data or run the transform's query.
- **Timeout**: the run took too long and Metabase stopped it.

## See test results

_Data Studio > Data transformation > [transform name] > Tests_

The **Tests** tab on a transform page lists the transform's tests, their checks, and the time and status of each test's last run.

![The Runs tab of a transform test showing when it was run and the status of each run](https://cdn.metabase.com/docs/057a62ccb69af0b9f7852cf24c08abb9d10f268ad7d078a8f5ef4b7391cf482d/transform-test-runs.png)

On a test's **Overview** tab, you'll see the status of the last run and the test's **Inputs** and **Output** sections. To see every run of the test, click the **Runs** tab. Click a run to see when it started and ended, its status, and who ran it.

## Run transform tests in CI

You can have CI run your transform tests before changes reach production. For example, a GitHub Action can start a temporary Metabase instance in Docker, import the content from the pull request's commit, and use the Metabase CLI to run every test.

If you use [Remote Sync](../semantic-layer/remote-sync.md), your transform tests are exported to your Git repository along with the transforms they test, so CI can import and run them.

## Further reading

- [Transforms overview](transforms-overview.md)
- [Transform inspector](inspector.md)
- [Data tests](../tools/data-tests.md)
- [Remote Sync](../semantic-layer/remote-sync.md)
