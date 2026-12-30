---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb transform"
summary: "Manage transforms."
---

# mb transform

Manage transforms.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Every command on this page needs `transforms` (v59+).

Agent skills:

- `mb skills get transform`: body shape, run-with-wait, iterate
- `mb skills get data-test`: make sure a transform is right: write and run its tests
- `mb skills get mbql`: MBQL source.query bodies

## mb transform list

List transforms.

```sh
mb transform list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb transform list
mb transform list --json
```

## mb transform get

Get a transform by id.

```sh
mb transform get <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Transform id. |

Examples:

```sh
mb transform get 1
mb transform get 1 --json
```

## mb transform dependencies

List the transforms a transform depends on.

Returns the upstream transforms in this transform\'s dependency graph — the ones that must run before it. The positional id is a transform id.

```sh
mb transform dependencies <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Transform id. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb transform dependencies 1
mb transform dependencies 1 --json
```

## mb transform create

Create a transform from JSON.

The JSON body needs a `name`, a `source` (the query to run — native SQL or MBQL — under `source.query`), and a `target` (the warehouse table to write, with `database`/`schema`/`name`). When `source.query` is an MBQL 5 query it is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass.

A Python source is `type: "python"` with its `body` and `source-tables` instead of a query; `mb schema transform create` prints every field.

```sh
mb transform create [flags]
```

| Flag              | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat transform.json | mb transform create
mb transform create --file transform.json
mb transform create --file transform.json --skip-validate
```

## mb transform update

Update a transform by id (partial).

Patches only the fields you send (any of `name`, `source`, `target`, `tag_ids`, …). When a new `source.query` is an MBQL 5 query it is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass.

```sh
mb transform update <id> [flags]
```

| Argument or flag  | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `<id>`            | Transform id.                                                                                                          |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat patch.json | mb transform update 1
mb transform update 1 --file patch.json
mb transform update 1 --body '{"name":"renamed"}'
mb transform update 1 --file patch.json --skip-validate
```

## mb transform delete

Delete a transform by id.

To fix a failing transform, use `mb transform update <id>` instead: it keeps the transform\'s id and `entity_id`, which deleting and creating it again doesn\'t. This command keeps the output table. To drop the table, run `mb transform delete-table <id>` first.

```sh
mb transform delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Transform id.      |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb transform delete 1 --yes
mb transform delete 1
```

## mb transform delete-table

Drop a transform\'s materialized output table (keeps the transform definition).

```sh
mb transform delete-table <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Transform id.      |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb transform delete-table 1 --yes
mb transform delete-table 1
```

## mb transform run

Trigger a transform run by id.

Starts a run and returns immediately. \--wait polls the run to a terminal status. \--sync additionally waits until the run\'s output table is registered and returns its `target_table_id`, so you can build MBQL cards against it — the run registers the table itself, so no separate `db sync-schema` is needed; \--sync implies waiting for the run. While waiting, a run that does not succeed exits 1.

Prints `{ message, run_id, final }`: `final` is `null` without `--wait`, else the finished run, whose `status` is `succeeded`, `failed`, `timeout` or `canceled`.

```sh
mb transform run <id> [flags]
```

| Argument or flag     | Description                                                                                            |
| -------------------- | ------------------------------------------------------------------------------------------------------ |
| `<id>`               | Transform id.                                                                                          |
| `--wait`             | Poll until the operation reaches a terminal state.                                                     |
| `--timeout <value>`  | Polling timeout in ms (used with \--wait). Default: `600000`.                                          |
| `--interval <value>` | Polling interval in ms (used with \--wait). Default: `2000`.                                           |
| `--sync`             | After a successful run, wait until the output table is registered and return its id (implies \--wait). |

Examples:

```sh
mb transform run 1
mb transform run 1 --wait --json
mb transform run 1 --sync --json
```

## mb transform cancel

Cancel the current run for a transform.

Exits 0 with `{ canceled: true, id }` once the server takes the cancel. A transform with no active run returns a 404, and the command exits 1.

```sh
mb transform cancel <id> [flags]
```

| Argument | Description   |
| -------- | ------------- |
| `<id>`   | Transform id. |

Examples:

```sh
mb transform cancel 1
mb transform cancel 1 --json
```

## mb transform get-run

Get a transform run by run id (not the transform id).

The positional id is a RUN id (from `transform runs`), not a transform id. To fetch a transform itself, use `transform get <id>`.

```sh
mb transform get-run <id> [flags]
```

| Argument | Description                        |
| -------- | ---------------------------------- |
| `<id>`   | Run id (from `mb transform runs`). |

Examples:

```sh
mb transform get-run 1
mb transform get-run 1 --json
```

## mb transform runs

List recent transform runs.

```sh
mb transform runs [flags]
```

| Flag                     | Description                              |
| ------------------------ | ---------------------------------------- |
| `--transform-id <value>` | Filter to runs of a single transform id. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb transform runs
mb transform runs --transform-id 1 --json
mb transform runs --limit 10 --json
```
