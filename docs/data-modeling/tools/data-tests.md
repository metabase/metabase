---
title: Data tests
summary: Check that metrics, segments, measures, and data actions return what you expect by running them on test data instead of your real tables.
---

# Data tests

{% include plans-blockquote.html feature="Data tests" is_plural=true %}

A data test runs a metric, segment, measure, or data action on test data you provide, then checks the result against what you expected. Use data tests to catch a change that breaks a definition before people rely on the wrong numbers.

Data tests work like [transform tests](../transforms/tests.md). Each test has [inputs and checks](../transforms/tests.md#components-of-a-test): the inputs stand in for your real tables, and the checks describe the result you expect.

## What you can test

| Item                                                            | Where to find its tests                                                         | What a test checks                     |
| --------------------------------------------------------------- | ------------------------------------------------------------------------------- | -------------------------------------- |
| [Metric](../semantic-layer/metrics.md)                          | _Data Studio > Semantic layer >_ the metric _> Tests_                           | The rows the metric's query returns.   |
| [Segment](../semantic-layer/segments.md)                        | _Data Studio > Connected data >_ the table _> Segments >_ the segment _> Tests_ | The rows the segment matches.          |
| [Measure](../semantic-layer/measures.md)                        | _Data Studio > Connected data >_ the table _> Measures >_ the measure _> Tests_ | The value the measure computes.        |
| [Data action](../data-actions.md#create-a-data-action-with-sql) | _Data Studio > Data actions >_ the action _> Tests_                             | The test tables after the action runs. |

You can also test questions and models with the [Metabase CLI](../../installation-and-operation/metabase-cli.md), but questions and models don't have a **Tests** tab.

Segments and measures on [published tables](../semantic-layer/published-tables.md) also have a **Tests** tab when you open them from **Semantic layer**.

Only data actions that you create with SQL have tests. Data actions that change one row of a table don't have a **Tests** tab.

## Create data tests

In Metabase, you can see and run data tests, but you can't create or edit them. To create a test, use the [Metabase CLI](../../installation-and-operation/metabase-cli.md), or add the test to the Git repository that [Remote Sync](../semantic-layer/remote-sync.md) syncs with.

## Data action tests can still change real data

When a test runs a data action, the action's SQL runs on the database's main connection, and reads and writes the test data in place of the tables that it names. The checks then read the test tables, and Metabase rolls back the run.

> **If the main connection's login can write to your tables, a test can change your real data.** A rollback doesn't undo everything that SQL can do. On databases where Metabase can't check the login's table privileges, like MySQL and ClickHouse, make sure the login is read-only before you run a test on a data action. See [Prerequisites and permissions for data tests](#prerequisites-and-permissions-for-data-tests).

The test tables don't have the keys, constraints, defaults, or triggers of the tables they stand in for, so a test can pass for SQL that fails on your real tables, or fail for SQL that works there. A [persisted model](../models/model-persistence.md) that the action's SQL uses runs as its query, not from its cached table.

## Parameters in data action tests

If the action's SQL has parameters, the test's **Parameters** section lists the values that the action runs with. A parameter that the test leaves out takes its default value.

## Run a data test

To run a test:

1. Open the item's **Tests** tab.
2. Click the test's name.
3. On the test's **Overview** tab, click **Run now**.

You can also run a test from the **Tests** tab: click the three-dot menu (**...**) next to the test and select **Run test**.

A run ends as **Passed**, **Failed**, **Error**, or **Timeout**, as for [transform tests](../transforms/tests.md#run-a-test).

## See the result of a run

To see the runs of a test, open the test and click the **Runs** tab. You can filter the runs by **Status**, and by when they started and ended.

Click a run to see when it started and ended, its status, who ran it, and its **Result**. For each check, the result shows the **Unexpected** rows that the check didn't expect, and the **Missing** rows that it expected but didn't get. Metabase shortens long text values in the result, so two values that look the same can still differ.

By default, Metabase keeps the result of a run for 30 days, and keeps a run in the list for 180 days. Metabase always keeps the newest run of each test. When a run has no stored result, its page says **This run has no stored result**.

A run's result can hold rows that your data permissions would otherwise hide, so only these people can see it:

- **Admins**, for every run.
- **The person who started the run**, as long as they can still run the test, and have [Can view](../../permissions/data.md#can-view-data-permission) data permission on the item's database, with no row and column security or impersonation.

Everyone else sees the run, but not its result.

## Prerequisites and permissions for data tests

Data tests are supported on the same databases as [transform tests](../transforms/tests.md#prerequisites-and-permissions), and need the same database setup: a writable connection, and a read-only main connection. To test a data action, the action's database also needs [data actions turned on](../data-actions.md#turn-on-data-actions-for-a-database).

Data tests are part of [Data Studio](../data-studio.md), so only admins and members of the [Data Analysts](../../people-and-groups/managing.md#data-analysts) group can see and run them. A member of the Data Analysts group also needs to be able to see the item to see its tests.

To run a test, you need permission to query the data that the item uses, and native query permission on the item's database (the [Query builder and native](../../permissions/data.md#query-builder-and-native-create-queries-permission) create queries permission). To run a test on a data action, you also need to be able to see every question that the action's SQL uses.

You can't run tests on a database where your group has [Impersonated](../../permissions/impersonation.md) view data permission. You can't run a test of an item that's archived or in the trash.

## Further reading

- [Transform tests](../transforms/tests.md)
- [Metabase CLI](../../installation-and-operation/metabase-cli.md)
- [Remote Sync](../semantic-layer/remote-sync.md)
