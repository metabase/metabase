---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb db"
summary: "Inspect and sync Metabase databases, and turn their data actions on or off."
---

# mb db

Inspect and sync Metabase databases, and turn their data actions on or off.

Alias: `mb database`.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get core`: the database traversal ladder and schema sync
- `mb skills get data-workflow`: model a raw database into clean tables

## Walk a database from tables to fields

Start with [`mb db get <db-id> --include tables`](#mb-db-get), the compact table map. Pick the relevant tables, then fetch their fields one table at a time with [`mb table fields <table-id>`](table.md#mb-table-fields). When the answer outgrows the `--max-bytes` cap, the error names the next command down the ladder.

On a warehouse with hundreds of tables, traverse by schema ([`mb db schemas <db-id>`](#mb-db-schemas), then [`mb db schema-tables <db-id> <schema>`](#mb-db-schema-tables)), or find tables by name with [`mb search <term> --models table --db-id <db-id>`](search.md).

## mb db list

List databases.

`--saved` adds the Saved Questions virtual database: id `-1337`, no `engine`, and under `--include tables` its tables are the saved questions, each with a `card__<id>` string id.

```sh
mb db list [flags]
```

| Flag                | Description                                                                                              |
| ------------------- | -------------------------------------------------------------------------------------------------------- |
| `--include <value>` | Hydrate related entities: tables (each database with its compact table map).                             |
| `--saved`           | Include the Saved Questions virtual database, where the server has `savedQuestionsDatabase` (up to v65). |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb db list
mb db list --json
mb db list --include tables --json
mb db list --saved --json
```

## mb db get

Get a database by id.

`--include tables` returns the table map (id, name, schema, description per table) — one call that fits most databases. `--include tables.fields` is the full rollup; on all but small databases prefer the map plus `mb table fields <table-id>` per table of interest.

```sh
mb db get <id> [flags]
```

| Argument or flag    | Description                                      |
| ------------------- | ------------------------------------------------ |
| `<id>`              | Database id.                                     |
| `--include <value>` | Hydrate related entities: tables\|tables.fields. |

Examples:

```sh
mb db get 1
mb db get 1 --json
mb db get 1 --include tables --json
mb db get 1 --include tables.fields --json
```

## mb db schemas

List schemas in a database.

A schema with no tables is left out.

```sh
mb db schemas <id> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<id>`   | Database id. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb db schemas 1
mb db schemas 1 --json
```

## mb db schema-tables

List tables in a database schema.

Returns the schema\'s tables sorted by display name, as compact rows without fields. For the columns of a table you need, use `mb table get <id> --include fields` or `mb table fields <id>`.

```sh
mb db schema-tables <id> <schema> [flags]
```

| Argument   | Description  |
| ---------- | ------------ |
| `<id>`     | Database id. |
| `<schema>` | Schema name. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb db schema-tables 1 public
mb db schema-tables 1 public --json
```

## mb db sync-schema

Trigger a manual schema sync for a database.

Queues an async schema sync and returns immediately. Pass \--wait to poll the database until its initial_sync_status reports `complete` (a database that has already finished its initial sync returns at once). To wait for a specific newly-materialized transform table to register, prefer `mb transform run <id> --sync`.

Prints `{ id, status: "ok" }`, plus `initial_sync_status` with `--wait`.

```sh
mb db sync-schema <id> [flags]
```

| Argument or flag     | Description                                                   |
| -------------------- | ------------------------------------------------------------- |
| `<id>`               | Database id.                                                  |
| `--wait`             | Poll until the operation reaches a terminal state.            |
| `--timeout <value>`  | Polling timeout in ms (used with \--wait). Default: `600000`. |
| `--interval <value>` | Polling interval in ms (used with \--wait). Default: `2000`.  |

Examples:

```sh
mb db sync-schema 1
mb db sync-schema 1 --wait --json
```

## mb db rescan-values

Trigger a rescan of cached field values for a database.

Queues an async rescan and returns immediately. Prints `{ id, status: "ok" }`.

```sh
mb db rescan-values <id> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<id>`   | Database id. |

Examples:

```sh
mb db rescan-values 1
mb db rescan-values 1 --json
```

## mb db set-data-actions

Enable or disable data actions for a database.

The Data actions toggle of Admin → Databases (the `database-enable-actions` database setting): while it is off, data actions on the database can be neither created nor run. Needs an admin. The driver must support writes: `mb db get <id> --full --json` lists `actions` in `features`. Answers the database with its `settings`.

```sh
mb db set-data-actions <id> <enabled> [flags]
```

| Argument    | Description                                           |
| ----------- | ----------------------------------------------------- |
| `<id>`      | Database id.                                          |
| `<enabled>` | `true` turns on data actions, `false` turns them off. |

Agent skills:

- `mb skills get data-action`: author and run data actions on the database

Examples:

```sh
mb db set-data-actions 2 true
mb db set-data-actions 2 false --json
```
