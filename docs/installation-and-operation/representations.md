---
title: Metabase representations
summary: Representations are YAML files that describe your questions, dashboards, metrics, and other Metabase content, so you can version, review, and edit that content as code.
---

# Metabase representations

{% include plans-blockquote.html feature="Serialization" %}

A representation is a YAML file that describes one item in your Metabase, like a question, a dashboard, or a metric. With your content in files, you can:

- Track changes to your content in Git, and review them in pull requests.
- Copy content from one Metabase to another.
- Have an [AI agent](../ai/agent-driven-development.md) create or edit content.

Representations describe your content, like a question's query and chart settings. They don't include the query's results.

## Get representations of your content

- [**Git integration**](../data-modeling/semantic-layer/git-integration.md) pushes representations to a Git repository, and pulls changes back into Metabase. Use Git integration if you want to review and publish changes from Git.
- [**Serialization**](./serialization.md) exports and imports representations with the API or a command. Use serialization for one-off copies, or to script your own workflow.

Both use the same format.

## Example representations

These pages each have an example file, with an explanation of its keys:

- [Questions](../questions/introduction.md#question-representation)
- [Dashboards](../dashboards/introduction.md#dashboard-representation)
- [Metrics](../data-modeling/semantic-layer/metrics.md#metric-representation)
- [Documents](../documents/introduction.md#document-representation)

Other items have representations too, including collections, models, segments, measures, snippets, and transforms. See [what gets exported](./serialization.md#what-gets-exported).

## What's in a representation

Here's the representation of a collection:

```yaml
name: Order reports
entity_id: Jm2xV8cQr5TzKd7wLh0Bn
serdes/meta:
  - model: Collection
```

Most representations have these keys:

- **`name`**: The item's name in Metabase.
- **`entity_id`**: The item's [entity ID](./serialization.md#metabase-uses-entity-ids-to-identify-metabase-items), which stays the same across Metabases.
- **`serdes/meta`**: The type of item. Questions, models, and metrics are all a `Card`. The `type` key says which one.

The other keys depend on the type of item. Metabase leaves some keys out of an export when they have their default value, like `archived: false`.

## How representations refer to each other

Numeric IDs, like the `42` in a question's URL, differ between Metabases, so representations use other identifiers:

| To refer to                       | Use                              | Example                                  |
| --------------------------------- | -------------------------------- | ---------------------------------------- |
| Metabase content, like a question | Its entity ID                    | `Wd3nT8xKq5LmZ1vRb7YcP`                  |
| A database                        | Its name in Metabase             | `Sample Database`                        |
| A table                           | A list: database, schema, table  | `[Sample Database, null, ORDERS]`        |
| A field                           | The table's list, plus the field | `[Sample Database, null, ORDERS, TOTAL]` |
| A person, like the creator        | Their email address              | `person@example.com`                     |

If the database doesn't have schemas, the schema is `null`.

Because representations refer to databases by name, give a database the same name in each Metabase that you import the content into.

## How representation files are organized

Metabase puts files in folders that match your collections. For example, here's **Our analytics** with a dashboard, a question, a metric, and a document that contains a chart:

```text
collections/
└── main/
    ├── monthly_orders_review.yaml
    ├── monthly_orders_review/
    │   └── orders_per_month.yaml
    ├── orders_overview.yaml
    ├── orders_per_month.yaml
    └── revenue.yaml
```

Questions saved to a dashboard or a document go in a folder named after the dashboard or document.

**To move an item to another collection, change its `collection_id`, not its folder.** Metabase ignores the folder when it imports a file. Set `collection_id` to the collection's entity ID:

```yaml
collection_id: Jm2xV8cQr5TzKd7wLh0Bn
```

Without a `collection_id`, the item goes in **Our analytics**. To put a collection inside another collection, set `parent_id` instead.

## Create or edit a representation

> **Importing a file overwrites the item with the same entity ID.** Import into a development Metabase first.

1. Edit an exported file, or start from one of the [examples](#example-representations).

2. If you're creating an item, give the item a new entity ID. To generate one, use the [Metabase CLI](./metabase-cli.md):

   ```sh
   mb nano-id
   ```

3. Check your files. From the folder that contains `collections`, run:

   ```sh
   mb serialization lint --folder .
   ```

   [The command](../cli/serialization.md#mb-serialization-lint) reports mistakes like an invalid query, or a reference to an item that isn't in your files. The command doesn't report a misspelled top-level key, like `dispaly` instead of `display`. An import ignores those keys, so check their spelling yourself.

4. Import the files with [Git integration](../data-modeling/semantic-layer/git-integration.md#pulling-changes-from-git) or [serialization](./serialization.md#how-import-works).

## Full specification

For every type of item and every key you can use, see the [Metabase Representation Format](https://github.com/metabase/representations) repository. The repository has the specification, a schema for each type of item, more examples, and an [npm package](https://www.npmjs.com/package/@metabase/representations) for checking files without a Metabase.

## Further reading

- [Serialization](./serialization.md)
- [Git integration](../data-modeling/semantic-layer/git-integration.md)
- [Agent-driven development](../ai/agent-driven-development.md)
- [Metabase CLI](./metabase-cli.md)
