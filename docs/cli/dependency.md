---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb dependency"
summary: "Trace what content depends on and what depends on it."
---

# mb dependency

Trace what content depends on and what depends on it.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `dependencyGraph` (token dependencies).

With `dependencyAsyncBackfill` (v60+, token dependencies), a background job recomputes the graph shortly after content changes, so a just-saved query can take a few seconds to appear.

`dependents`, `broken` and `unreferenced` leave out archived cards, dashboards, documents, snippets, actions, segments and measures. With `dependencyKeepsArchivedSources` (v63+, token dependencies), `graph` includes archived upstream entities, `unreferenced` and `breaking` keep dropped and hidden tables, and `breaking` keeps archived sources; older servers leave them out, and no flag brings them back.

Metabase records an edge from each card, dashboard, document, snippet, transform, sandbox, segment, measure or action to what it reads (a table, a card, a snippet, a transform\'s output), and analyzes each dependent\'s query for errors it traces back to what it reads.

With `dataTestDependencyGraph` (v67+), saved data tests (`transform-test`, `card-test`, `segment-test`, `measure-test`, `action-test`) and test fixtures (`test-fixture`) are entities too, and `dependents_count` counts them. It counts a card test under its card\'s type: `question-test`, `model-test` or `metric-test`.

## What each row holds

Every row is `{ id, type, data }`, plus `dependents_count` where the command reports it: a map from usage kind (`question`, `model`, `metric`, `dashboard`, `document`, `transform`, …) to how many entities depend directly on the row, or `null` when nothing does. `data` names and places the entity: every kind but a sandbox has a `name`, and each kind also carries:

| Entity | `data` carries |
| --- | --- |
| Table | `display_name`, `db_id`, `schema` and `db` (`{ id, name }`) |
| Card | `type` (`question`, `model` or `metric`), `database_id`, `view_count`, `collection`, and the `dashboard` or `document` it lives in, if any |
| Dashboard, document | `view_count` and `collection` |
| Snippet | `collection` |
| Action | `type` (`query` or `implicit`) and `collection` |
| Segment, measure, sandbox | `table` (`{ id, name, display_name }`) |
| Transform | `description`, with `table` always `null` |
| Data test | `description` |
| Test fixture | nothing beyond its `name` |

`--full` adds the heavier fields: a table\'s `fields`, a card\'s `result_metadata`, a data test\'s subject (under `transform`, `card`, `segment`, `measure` or `action`), creators and last-edit info.

## An entity\'s location

An entity\'s location is the dashboard, document or collection that holds a card, a table\'s database, a segment\'s or measure\'s table, or the collection of a snippet, dashboard, document or action. A data test\'s location is the name of the entity it checks, and a test fixture has none. `--query` matches it as well as the name, `--sort-column location` sorts by it, and the text table shows it. A sandbox has none, so `unreferenced` and `breaking` sort it by id.

A transform\'s row carries no collection. `unreferenced` and `breaking` match and sort it by its collection\'s name (`Transforms` at the root); `dependents`, `broken` and the text table give it no location.

## mb dependency graph

Show everything an entity depends on, directly or transitively.

`nodes` holds the entity itself plus every table, card, snippet, transform or other entity it reads from, each with its `dependents_count` by kind; `edges` run from a dependent to what it depends on. Pass `--full` for the heavier hydrations on each node (a table\'s `fields`, a card\'s `result_metadata`).

```sh
mb dependency graph <type> <id> [flags]
```

| Argument | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| -------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `<type>` | Entity kind (table \| card \| snippet \| transform \| dashboard \| document \| sandbox \| segment \| measure \| action \| data-app \| transform-test \| card-test \| segment-test \| measure-test \| action-test \| test-fixture). A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+). |
| `<id>`   | Entity id.                                                                                                                                                                                                                                                                                                                                                                                                                                                          |

Examples:

```sh
mb dependency graph card 1
mb dependency graph table 12 --json
mb dependency graph transform 3 --fields edges
```

## mb dependency dependents

List the entities that depend directly on an entity.

Each row is a dependent with its own `dependents_count` by kind, so a chain can be followed one hop at a time. `--broken` keeps only the dependents whose query analysis failed, whatever the cause, and each row\'s `dependents_count` then counts only its broken dependents. The server sorts and filters; the window is applied here.

```sh
mb dependency dependents <type> <id> [flags]
```

| Argument or flag                 | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `<type>`                         | Entity kind (table \| card \| snippet \| transform \| dashboard \| document \| sandbox \| segment \| measure \| action \| data-app \| transform-test \| card-test \| segment-test \| measure-test \| action-test \| test-fixture). A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+). |
| `<id>`                           | Entity id.                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| `--dependent-types <value>`      | Comma-separated entity kinds to keep: table,card,snippet,transform,dashboard,document,sandbox,segment,measure,action,data-app,transform-test,card-test,segment-test,measure-test,action-test,test-fixture. A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+).                         |
| `--dependent-card-types <value>` | Comma-separated card kinds to keep (narrows card dependents only): question,model,metric.                                                                                                                                                                                                                                                                                                                                                                           |
| `--sort-column <value>`          | Sort by: name\|location\|view-count (default: name).                                                                                                                                                                                                                                                                                                                                                                                                                |
| `--include-personal-collections` | Also list content in personal collections, which is left out by default.                                                                                                                                                                                                                                                                                                                                                                                            |
| `--sort-direction <value>`       | Sort direction: asc\|desc (default: asc).                                                                                                                                                                                                                                                                                                                                                                                                                           |
| `--query <value>`                | Keep entities whose name or location contains this text (case-insensitive); must not be blank.                                                                                                                                                                                                                                                                                                                                                                      |
| `--broken`                       | Only the dependents whose query analysis failed, whatever the cause.                                                                                                                                                                                                                                                                                                                                                                                                |

Also takes the [list](start.md#list-flags) flags.

Also needs `dependencyItemListings` (v59+, token dependencies).

Examples:

```sh
mb dependency dependents table 12
mb dependency dependents card 1 --dependent-types card,dashboard --json
mb dependency dependents table 12 --broken --json
mb dependency dependents card 1 --sort-column view-count --sort-direction desc
```

## mb dependency broken

List the dependents whose queries an entity has broken.

An entity is listed when Metabase\'s query analysis traced a validation error in it (a missing column, a syntax error) back to this entity, whether it reads the entity directly or through others. Only a table, a card or a transform is traced as the cause, and on a server with `dependencySegmentMeasureActionErrorSources` (v67+, token dependencies) a segment, a measure or an action too, so any other `<type>` lists nothing. Rows carry no `dependents_count`. `mb dependency dependents <type> <id> --broken` answers a different set: the direct dependents whose analysis failed for any cause.

A transform is traced as the cause only on a server with `dependencyTransformErrorSources` (v63+, token dependencies) and on some earlier patch releases.

```sh
mb dependency broken <type> <id> [flags]
```

| Argument or flag                 | Description                                                                                                                                                                                                                                                                                                                                                                                                                                                         |
| -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `<type>`                         | Entity kind (table \| card \| snippet \| transform \| dashboard \| document \| sandbox \| segment \| measure \| action \| data-app \| transform-test \| card-test \| segment-test \| measure-test \| action-test \| test-fixture). A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+). |
| `<id>`                           | Entity id.                                                                                                                                                                                                                                                                                                                                                                                                                                                          |
| `--dependent-types <value>`      | Comma-separated entity kinds to keep: table,card,snippet,transform,dashboard,document,sandbox,segment,measure,action,data-app,transform-test,card-test,segment-test,measure-test,action-test,test-fixture. A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+).                         |
| `--dependent-card-types <value>` | Comma-separated card kinds to keep (narrows card dependents only): question,model,metric.                                                                                                                                                                                                                                                                                                                                                                           |
| `--sort-column <value>`          | Sort by: name\|location\|view-count (default: name).                                                                                                                                                                                                                                                                                                                                                                                                                |
| `--include-personal-collections` | Also list content in personal collections, which is left out by default.                                                                                                                                                                                                                                                                                                                                                                                            |
| `--sort-direction <value>`       | Sort direction: asc\|desc (default: asc).                                                                                                                                                                                                                                                                                                                                                                                                                           |

Also takes the [list](start.md#list-flags) flags.

Also needs `dependencyItemListings` (v59+, token dependencies).

Examples:

```sh
mb dependency broken table 12
mb dependency broken card 1 --dependent-types card --json
```

## mb dependency unreferenced

List the entities no readable, unarchived content depends on, across the instance.

Only a dependent the caller can read and that is not archived counts, so an entity used only by archived content, or by content in collections the caller cannot read, is listed. Every entity kind is listed unless `--types` narrows it, except that a server with `dataTestDependencyGraph` (v67+) lists saved data tests only when `--types` names them and counts an edge from a saved test as a use only of a test fixture. A `--query` leaves sandboxes out, since they have no name or location to match. The server pages the answer, so `total` is its count and `--limit` / `--offset` size the request.

```sh
mb dependency unreferenced [flags]
```

| Flag                             | Description                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `--types <value>`                | Comma-separated entity kinds to list: table,card,snippet,transform,dashboard,document,sandbox,segment,measure,action,data-app,transform-test,card-test,segment-test,measure-test,action-test,test-fixture. A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+). |
| `--card-types <value>`           | Comma-separated card kinds to list (narrows cards only): question,model,metric.                                                                                                                                                                                                                                                                                                                                                             |
| `--query <value>`                | Keep entities whose name or location contains this text (case-insensitive); must not be blank.                                                                                                                                                                                                                                                                                                                                              |
| `--sort-column <value>`          | Sort by: name\|location\|dependents-with-errors\|dependents-errors (default: name).                                                                                                                                                                                                                                                                                                                                                         |
| `--include-personal-collections` | Also list content in personal collections, which is left out by default.                                                                                                                                                                                                                                                                                                                                                                    |
| `--sort-direction <value>`       | Sort direction: asc\|desc (default: asc).                                                                                                                                                                                                                                                                                                                                                                                                   |

Also takes the [list](start.md#list-flags) flags.

Also needs `dependencyItemListings` (v59+, token dependencies).

Examples:

```sh
mb dependency unreferenced
mb dependency unreferenced --types card --card-types model,metric --json
mb dependency unreferenced --query orders --sort-column location --json
```

## mb dependency breaking

List the entities whose dependents carry query errors, across the whole instance.

Each row is a source of breakage with `dependents_errors`, the validation errors query analysis traced back to it, each naming the dependent it was found in. Without `--types`, cards and tables are listed, and on a server with `dependencySegmentMeasureActionErrorSources` (v67+, token dependencies) every kind that can be a source. A table, a card or a transform can be a source, and on such a server a segment, a measure or an action too; any other kind lists nothing. The server pages the answer, so `total` is its count and `--limit` / `--offset` size the request.

Each error names its dependent as `analyzed_entity_type` and `analyzed_entity_id`, and carries an `error_type`. A transform can be a source only on a server with `dependencyTransformErrorSources` (v63+, token dependencies) and on some earlier patch releases.

```sh
mb dependency breaking [flags]
```

| Flag                             | Description                                                                                                                                                                                                                                                                                                                                                                                                                                 |
| -------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `--types <value>`                | Comma-separated entity kinds to list: table,card,snippet,transform,dashboard,document,sandbox,segment,measure,action,data-app,transform-test,card-test,segment-test,measure-test,action-test,test-fixture. A `measure` needs `measureDependencyGraph` (v59+), an `action` `actionDependencyGraph` (v65+), a `data-app` `dataAppDependencyGraph` (v65+, token dependencies), a data test or `test-fixture` `dataTestDependencyGraph` (v67+). |
| `--card-types <value>`           | Comma-separated card kinds to list (narrows cards only): question,model,metric.                                                                                                                                                                                                                                                                                                                                                             |
| `--query <value>`                | Keep entities whose name or location contains this text (case-insensitive); must not be blank.                                                                                                                                                                                                                                                                                                                                              |
| `--sort-column <value>`          | Sort by: name\|location\|dependents-with-errors\|dependents-errors (default: name).                                                                                                                                                                                                                                                                                                                                                         |
| `--include-personal-collections` | Also list content in personal collections, which is left out by default.                                                                                                                                                                                                                                                                                                                                                                    |
| `--sort-direction <value>`       | Sort direction: asc\|desc (default: asc).                                                                                                                                                                                                                                                                                                                                                                                                   |

Also takes the [list](start.md#list-flags) flags.

Also needs `dependencyItemListings` (v59+, token dependencies).

Examples:

```sh
mb dependency breaking
mb dependency breaking --types table --json
mb dependency breaking --sort-column dependents-errors --sort-direction desc --json
```
