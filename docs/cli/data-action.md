---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb data-action"
summary: "Manage Metabase data actions."
---

# mb data-action

Manage Metabase data actions.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get data-action`: author and run data actions
- `mb skills get native-sql`: the data action\'s native query and its template tags

## mb data-action list

List data actions.

```sh
mb data-action list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb data-action list
mb data-action list --json
```

## mb data-action get

Get a data action by id.

```sh
mb data-action get <id> [flags]
```

| Argument | Description     |
| -------- | --------------- |
| `<id>`   | Data action id. |

Examples:

```sh
mb data-action get 1
mb data-action get 1 --json --full
```

## mb data-action create

Create a data action from JSON.

A data action writes to a database, filed in a collection. A table action inserts, updates, or deletes one row of a table: the JSON body needs `name`, `type: "implicit"`, `kind` (`row/create`, `row/update`, or `row/delete`), and `table_id`, a table with exactly one primary key, and Metabase derives its parameters from the table\'s columns. A query action is a parameterized native query: the body needs `name`, `type: "query"`, a native `dataset_query` whose `{% raw %}{{tag}}{% endraw %}` placeholders are its inputs and whose `database` the action writes to, and `parameters` targeting those tags. `collection_id` picks a collection in the `data-actions` or `data-apps` namespace (omit for the data actions root; a regular collection is refused, and a data app\'s collection takes a table action only on a table published to the Library). Data actions must be enabled on the database (`mb db set-data-actions <id> true`). An MBQL 5 `dataset_query` is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass.

```sh
mb data-action create [flags]
```

| Flag              | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Needs `dataActionsWithoutModel` (v65+).

Examples:

```sh
cat data-action.json | mb data-action create
mb data-action create --file data-action.json
mb data-action create --file data-action.json --skip-validate
mb data-action create --body '{"name":"Add customer","type":"implicit","kind":"row/create","table_id":12}'
```

## mb data-action update

Update a data action by id.

The JSON body carries only the fields to change. A new MBQL 5 `dataset_query` is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass. `collection_id` needs `dataActionCollections` (v65+) and `table_id` needs `dataActionsWithoutModel` (v65+); the CLI refuses them on an older server, which would ignore them but answer as if it had applied them.

The fields a body can change are `name`, `parameters`, `collection_id`, `description`, `visualization_settings` and `archived`, plus a query action\'s `dataset_query` or a table action\'s `kind` and `table_id`, never both.

```sh
mb data-action update <id> [flags]
```

| Argument or flag  | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `<id>`            | Data action id.                                                                                                        |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat patch.json | mb data-action update 1
mb data-action update 1 --file patch.json
mb data-action update 1 --body '{"name":"Rename an order"}'
```

## mb data-action archive

Archive (soft-delete) a data action by id.

```sh
mb data-action archive <id> [flags]
```

| Argument | Description     |
| -------- | --------------- |
| `<id>`   | Data action id. |

Examples:

```sh
mb data-action archive 1
```

## mb data-action delete

Delete a data action by id.

Deletes the data action and the dashboard buttons that run it.

```sh
mb data-action delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Data action id.    |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb data-action delete 1 --yes
mb data-action delete 1
```

## mb data-action execute

Run a data action by id.

The JSON body is `{"parameters": {...}}`, keyed by the data action\'s parameter ids; a table action\'s are its table\'s column names, and an update or a delete picks its row by the primary key. The data action writes to its database, so a run cannot be undone by the CLI. A query action answers `rows-affected`; a table action answers `rows-updated`, `rows-deleted`, or the `created-row`.

```sh
mb data-action execute <id> [flags]
```

| Argument | Description     |
| -------- | --------------- |
| `<id>`   | Data action id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb data-action execute 1 --body '{"parameters":{"id":1,"note":"rush"}}'
mb data-action execute 1 --file values.json
```
