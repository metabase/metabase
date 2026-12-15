---
title: Build a semantic layer
summary: How to use transforms, table metadata, segments, measures, metrics, the glossary, and published tables to build a semantic layer in Metabase.
---

# Build a semantic layer

![A flow diagram of the example semantic layer. A transform reads raw billing payments and CRM accounts tables and writes a payments table, which you publish. The published payments table feeds a Business plan payments segment and two measures, Net amount and Paying accounts. The two measures and the segment feed the Revenue per account metric. People and AI agents use the published table and the metric, and the glossary gives them terms like Bluebird, Pod, and PMR.](images/semantic-layer-dependencies.png)

A semantic layer is where you write down how your company calculates its numbers and what its terms mean, so that people and AI agents like [Metabot](../ai/metabot.md) all work from the same definitions.

For example, there are several ways to calculate "revenue last quarter" from a `payments` table. You can include or exclude tax, refunds, and test accounts, and you can count by invoice date or by payment date. Your semantic layer defines which version is "revenue."

Here's how we'd build a semantic layer in Metabase:

1. [Shape your data](#step-1-shape-your-data) with transforms.
2. [Describe your tables](#step-2-describe-your-tables) with metadata.
3. [Define your business logic](#step-3-define-your-business-logic) with segments, measures, metrics, and glossary terms.
4. [Curate trusted content](#step-4-curate-trusted-content) by publishing tables and metrics.
5. [Govern access and changes](#step-5-govern-access-and-changes) with permissions, dependency checks, and Git integration.

Each step builds on the ones before it (a metric is only as good as the table metadata behind it), but you can skip any step you don't need.

In the examples, we'll define revenue using a `payments` table and an `accounts` table.

## Before you start

Most of this work happens in [Data Studio](data-studio.md), which you can use if you're an admin or, on Pro and Enterprise plans, in the [Data Analysts](../people-and-groups/managing.md#data-analysts) group.

Available on all plans:

- Query-based [transforms](transforms/transforms-overview.md) on self-hosted Metabase. On Metabase Cloud, transforms need an add-on (with some free runs for you to try them out). See [Transform add-ons](transforms/addons.md).
- [Table metadata](metadata/managing-tables.md).
- [Segments](semantic-layer/segments.md) and [measures](semantic-layer/measures.md).
- The [glossary](semantic-layer/glossary.md).

Available on Pro and Enterprise plans:

- [Published tables](semantic-layer/published-tables.md) and [published metrics](semantic-layer/library.md#metrics).
- [Official collections](../exploration-and-organization/collections.md#official-collections)
- The [dependency graph](tools/graph.md)
- [Git integration](semantic-layer/git-integration.md)
- Metabot's [Verified or curated content](../ai/settings.md#verified-or-curated-content) setting
- The [Data Analysts](../people-and-groups/managing.md#data-analysts) group
- [Advanced permission controls](../permissions/data.md)

For Git integration, you'll also need to have a git repository where your synced Metabase content will live.

You don't have to build everything at once. Start with one metric, like revenue, and set up the tables it uses. Your next metrics will use many of the same tables.

## Step 1: Shape your data

![The definition of the Payments transform: a SQL query that joins invoices to accounts, removes duplicates, and filters out internal test accounts.](images/guide-transforms.png)

Raw data usually isn't in the shape you want to analyze. Data about one thing might come from several sources, like payments from your billing system and accounts from your CRM. Some rows might be duplicates, for example when the same event gets recorded twice. And some of the logic your definitions depend on, like which accounts are internal test accounts, might not be stored anywhere.

You can fix these kinds of problems with [transforms](transforms/transforms-overview.md). A transform runs a query and saves the results as a table in your database. Use transforms to:

- Combine tables from different sources into one table.
- Remove duplicate rows.
- Join tables ahead of time. We [don't recommend joins in metric definitions](semantic-layer/metrics.md#metric-data-sources).
- Calculate per-row values that depend on other rows or tables, like converting amounts to one currency with an exchange rate table. A [metric formula](semantic-layer/metrics.md#metric-formula) has to be an aggregation, so it can't do this.
- Compute flags that several definitions share, like whether an account is internal.

In our example, the `payments` transform:

- Combines charges and refunds into one table, with refunds as negative amounts.
- Removes duplicate payments.
- Converts every payment to USD, and adds a `net_amount` column with the amount without tax.
- Removes payments from internal test accounts.
- Joins the `accounts` table to add each account's `plan`.

Some problems don't need a transform. For example, you can give status codes readable names with metadata in [step 2](#step-2-describe-your-tables).

To keep transforms up to date, [tag](transforms/jobs-and-runs.md#transform-tags) them and create a [job](transforms/jobs-and-runs.md#jobs) that runs those tags on a schedule.

By default, each run rebuilds the transform's whole table. For large tables that keep growing, like `payments`, you can make the transform [incremental](transforms/transforms-overview.md#incremental-transforms), so each run only processes the rows added since the last run. Metabase adds those rows to the table. If you set a [merge key](transforms/transforms-overview.md#add-merge-keys-to-upsert-rows), Metabase updates existing rows instead of adding duplicates.

See more: [Transforms overview](transforms/transforms-overview.md).

## Step 2: Describe your tables

![The Net amount column of the payments table, with a description and the Currency semantic type.](images/guide-field-metadata.png)

Metadata tells people and AI agents what your data means and how to use it. You'll find it in _Data Studio > Connected data_. See [Managing tables](metadata/managing-tables.md).

### Hide tables and columns

Set the [visibility layer](metadata/managing-tables.md#visibility-layer) of your raw tables to **Hidden** so they don't show up in the query builder or in Metabot's search. Set tables that are ready to use, like your transform outputs, to **Final**.

To hide columns people and AI agents don't need, like internal IDs or load timestamps, set their [visibility](metadata/metadata-editing.md#field-visibility) to **Do not include**. Hidden columns don't show up in the query builder.

**Hiding columns is NOT a permissions solution**: people with SQL access can still query hidden tables and columns. To actually restrict access, use [data permissions](../permissions/data.md).

### Rename and describe tables and columns

Give tables and columns names that people and AI agents can understand. For example, show `acct_id` as "Account" and `amt_usd` as "Amount". See [Field name and description](metadata/metadata-editing.md#field-name-and-description).

Give each table and column a description, especially for anything that isn't obvious from the data itself. For example: "One row per charge or refund. Refunds are negative. Amounts in USD."

AI agents read these descriptions too. See [Add descriptions to tables, columns, models, and metrics](../ai/configure-metabot-context.md#add-descriptions-to-tables-columns-models-and-metrics).

### Set semantic types

Set amount columns to **Currency** so Metabase formats them as money. Set columns with only a handful of values to **Category**. See [Semantic types](metadata/semantic-types.md).

### Connect related tables with foreign keys

If your database doesn't declare foreign keys, Metabase doesn't know that `payments.account_id` points to `accounts`. You can tell it by setting the column's semantic type to [Foreign Key](metadata/semantic-types.md#semantic-types-for-any-field).

With foreign keys, people and AI agents can group payments by account columns like plan or region without writing a join. People can also click through from a payment to its account. You can also add `accounts` columns to the dimensions of a metric built on `payments`. See [Dimensions from related tables](semantic-layer/metrics.md#dimensions-from-related-tables).

### Show names instead of IDs

Use [display values](metadata/metadata-editing.md#display-values) to show something readable, like an account's name, instead of an ID.

For columns with only a few distinct values, like status or region, set [Filtering](metadata/metadata-editing.md#filtering) to **A list of all values**.

### Assign owners

Set an [owner](metadata/managing-tables.md#owner) for each table, either a Metabase user or an email address, so people know who to ask about it.

## Step 3: Define your business logic

![The definition of the Revenue per account metric: the Payments table, and a formula that divides the Net amount measure by the Paying accounts measure.](images/guide-metric.png)

Segments, measures, and metrics define calculations. The glossary defines terms.

| Tool                                   | Defines                        | Example                                                             |
| -------------------------------------- | ------------------------------ | ------------------------------------------------------------------- |
| [Segment](semantic-layer/segments.md)  | A saved filter on a table      | Business plan payments: payments from accounts on the Business plan |
| [Measure](semantic-layer/measures.md)  | A saved aggregation on a table | Paying accounts: number of distinct accounts with a payment         |
| [Metric](semantic-layer/metrics.md)    | A standard calculation         | Revenue per account: net amount divided by paying accounts          |
| [Glossary](semantic-layer/glossary.md) | A business term                | Bluebird: internal codename for the Business plan                   |

### Create segments

A [segment](semantic-layer/segments.md) is a saved filter on a table. With segments, people and AI agents can use a filter like Business plan payments instead of rebuilding the conditions themselves, and you can use segments in metrics. For example, create a "Business plan payments" segment on `payments` that keeps only payments where `plan` is Business. See [Create segments](semantic-layer/segments.md#create-segments).

### Create measures

A [measure](semantic-layer/measures.md) is a saved aggregation on a table. With measures, people and AI agents can use a calculation like paying accounts instead of writing the formula themselves, and you can combine measures into metrics. In our example, create two measures on `payments`:

- **Net amount**: `Sum([Net Amount])`
- **Paying accounts**: `Distinct([Account ID])`

See [Create measures](semantic-layer/measures.md#create-measures).

### Create metrics

A [metric](semantic-layer/metrics.md) is a standard calculation that people and AI agents can reuse. You can build metrics out of measures. In our example, create a "Revenue per account" metric on `payments` that's `[Net amount] / [Paying accounts]`. People and AI agents can then break it out by month or by plan.

Metrics live in collections. On Pro and Enterprise plans, you can [publish](#publish-metrics) the ones you want people and AI agents to use. See [Create a metric](semantic-layer/metrics.md#create-a-metric).

Give each metric a description that spells out what's in and what's out. Metabot reads metric descriptions, too.

### Set a metric's default date

Pick which date column Metabase uses when it displays a metric. For revenue per account, that'd be the payment date. See [Curate a metric's dimensions](semantic-layer/metrics.md#curate-a-metrics-dimensions).

### Add glossary terms

Use the [glossary](semantic-layer/glossary.md) to define terms that are specific to your company, like codenames, team names, and abbreviations. For example:

- **Bluebird**: Our internal codename for the Business plan.
- **Pod**: A sales team that covers one territory. Pods are named after cities, like the Lisbon pod.
- **PMR**: Payment method rescue. The emails we send when a customer's card is declined.

Metabot uses glossary terms to make sense of questions. See [Use the glossary to give Metabot context](semantic-layer/glossary.md#use-the-glossary-to-give-metabot-context).

## Step 4: Curate trusted content

![The semantic layer in Data Studio, with the published Payments table and the New menu open to add a published table or a metric.](images/guide-semantic-layer.png)

{% include plans-blockquote.html feature="Published tables and metrics" is_plural=true%}

Publishing marks tables and metrics as curated: the ones people and AI agents can trust and should start from. Published tables and metrics show up in the **Library** section of the navigation sidebar, and first in the data picker.

You manage published content in _Data Studio > Library > Semantic layer_.

### Publish tables

[Publish](semantic-layer/published-tables.md#publish-a-table-from-the-semantic-layer) the final tables your transforms created in [step 1](#step-1-shape-your-data) to your semantic layer. Put them in **Data** collection in the semantic layer, or one of its subcollections.

Data pickers prioritize published tables as sources for new questions, so they'll show up first in dropdown menus.

Groups that can view the table and the collection you publish a table to can get query access to the table. See [Control who can see and edit published content](#control-who-can-see-and-edit-published-content).

### Publish metrics

Save the metrics you want people and AI agents to use in **Metrics**, or move existing metrics there to signal that the metrics are official (that is, the metrics the agents should prefer when giving answers).

### Use official collections and verification

Put important dashboards and questions built on your published tables in an [official collection](../exploration-and-organization/collections.md#official-collections). You can also [verify](../exploration-and-organization/content-verification.md) individual questions and models.

## Step 5: Govern access and changes

![The dependency graph of the Revenue per account metric: the accounts and invoices tables feed the Payments transform, which generates the payments table. The table feeds the Net amount and Paying accounts measures, and the measures feed the metric.](images/guide-dependencies.png)

### Control who can see and edit published content

{% include plans-blockquote.html feature="Published tables and metrics and advanced permissions" is_plural=true %}

Two kinds of permissions control access to your semantic layer:

- [Data permissions](../permissions/data.md) control what each group can see and query in your tables, including which rows and columns.
- [Collection permissions](semantic-layer/library.md#library-permissions) control who can see and edit published tables and metrics. Groups with **View** access can use them. Groups with **Curate** access to metrics can create and edit metrics from the main app.

Only admins and data analysts can publish tables and create segments and measures.

> Publishing a table lets groups that can view its collection query the table in the query builder, even if their data permissions don't let them create queries. Their **View data** permission still applies.

### Limit Metabot to curated content

To keep Metabot to your curated content, turn on its [Verified or curated content](../ai/settings.md#verified-or-curated-content) setting. Metabot will then only use content that's verified, in an official collection, or published. Published tables only count if their visibility layer is **Final**. The setting doesn't apply when Metabot writes or edits SQL. 

If you use Git integration with [Mark synced content as official](semantic-layer/git-integration.md#marking-synced-content-as-official) turned on, Metabot uses synced content and published content instead.

See also [Configure Metabot's context](../ai/configure-metabot-context.md).

### Check dependencies before changing a definition

{% include plans-blockquote.html feature="Dependency graph" %}

Before you change a transform, segment, measure, or metric, check its **Dependencies** tab in Data Studio (or the [dependency graph](tools/graph.md)) to see what uses it.

For example, suppose some internal test accounts slipped through, and you need to fix the transform that removes them. The transform's dependencies show the tables it creates, the transforms, segments, measures, and metrics built on those tables, and the questions and dashboards built on those.

Running the transform won't rerun the transforms that read its output. To update those too, use **Run this and all downstream transforms** on the transform's **Run** tab, or wait for the job that runs them. Once the source tables are updated, questions, metrics, and dashboards show the corrected data. To find anything with broken dependencies, see [Dependency diagnostics](../monitor/dependency-diagnostics.md).

### Review changes in Git

{% include plans-blockquote.html feature="Git integration" %}

[Git integration](semantic-layer/git-integration.md) syncs published tables and metrics, transforms, the glossary, SQL snippets, and any collections you pick to a Git repository. That way, you can make changes in a development Metabase (set to **Use git-backed version control**), review them in pull requests, and have your production Metabase (set to **Publish from Git**) pull in the approved changes.

Git integration includes metadata for published tables, like descriptions and visibility layers, but not permissions. See [What Metabase syncs](semantic-layer/git-integration.md#what-metabase-syncs).

## Further reading

- [Data Studio](data-studio.md)
- [Transforms](transforms/transforms-overview.md)
- [Managing tables](metadata/managing-tables.md)
- [Segments](semantic-layer/segments.md)
- [Measures](semantic-layer/measures.md)
- [Metrics](semantic-layer/metrics.md)
- [Glossary](semantic-layer/glossary.md)
- [Library](semantic-layer/library.md)
- [Dependency graph](tools/graph.md)
- [Git integration](semantic-layer/git-integration.md)
- [Configure Metabot's context](../ai/configure-metabot-context.md)
