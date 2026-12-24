---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb table"
summary: "Manage tables."
---

# mb table

Manage tables.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get metadata`: table and column metadata, semantic types, visibility

## mb table list

List tables, optionally filtered.

Returns a flat, compact list without fields. When you know the schema, start with `mb db schema-tables <db-id> <schema>` instead. `--db-id` filters on the client, and so does `--data-layer` on a server with `tableVisibilityType` (up to v65), which would filter on the layer it stores and miss a table hidden through `visibility_type`. The server applies the other filters. A boolean filter that needs a feature is refused before the request (exit 2) on a server without it. So are `--visibility-type` on a server without `tableVisibilityType` and, where `--data-layer` filters on the client, a layer name the server doesn\'t use.

```sh
mb table list [flags]
```

| Flag                          | Description                                                                                                                                                       |
| ----------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `--db-id <value>`             | Filter by database id.                                                                                                                                            |
| `--term <value>`              | Match table names and display names by prefix, and display names by the start of any word too (`ite` matches Order Items); `*` is a wildcard.                     |
| `--visibility-type <value>`   | Only tables hidden this way, on a server with `tableVisibilityType` (up to v65); a newer one takes \--data-layer hidden. One of hidden\|technical\|cruft.         |
| `--data-layer <value>`        | Only tables whose data_layer reads as this layer: final\|internal\|hidden; a server without `tableDataLayerTiers` (v59+) names them gold\|silver\|bronze\|copper. |
| `--data-source <value>`       | Only tables from this data source: unknown\|ingested\|metabase-transform\|transform\|source-data\|upload.                                                         |
| `--owner-user-id <value>`     | Only tables owned by this user id.                                                                                                                                |
| `--owner-email <value>`       | Only tables owned by this email.                                                                                                                                  |
| `--orphan-only`               | Only tables with no owner.                                                                                                                                        |
| `--unused-only`               | Only tables nothing depends on; needs `tableUnusedFilter` (token dependencies).                                                                                   |
| `--published-only`            | Only tables published to the library; needs `tableListPublishedFilter` (v63+).                                                                                    |
| `--can-query`                 | Only tables you can run queries against; needs `tableListAccessFilters` (v59+).                                                                                   |
| `--can-write`                 | Only tables whose data model you can edit; needs `tableListAccessFilters` (v59+).                                                                                 |
| `--include-transform-targets` | Also list the inactive tables a transform writes to, which carry `active: false`; needs `tableListTransformTargets` (v60+).                                       |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb table list
mb table list --db-id 1 --json
mb table list --term order --can-query --json
mb table list --data-layer hidden --orphan-only --json
```

## mb table get

Get a table by id; pass \--include fields to bundle hydrated fields.

Returns the table without its fields. `--include fields` adds its columns as `fields`, with each field\'s FK `target` and `dimensions` under `--full`: the usual way to inspect a table\'s fields. `mb table fields <id>` returns the fields alone, as a list.

```sh
mb table get <id> [flags]
```

| Argument or flag    | Description                       |
| ------------------- | --------------------------------- |
| `<id>`              | Table id.                         |
| `--include <value>` | Hydrate related entities: fields. |

Examples:

```sh
mb table get 42
mb table get 42 --json
mb table get 42 --include fields --json
```

## mb table fields

List fields on a table.

```sh
mb table fields <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Table id.   |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb table fields 42
mb table fields 42 --json
```

## mb table fks

List the foreign keys pointing at a table.

Lists every active field whose `fk_target_field_id` is an active, unretired field of this table, the table\'s own self-references included. The server leaves out origin fields in inactive tables and in tables the caller cannot read, so a non-admin sees only the foreign keys from tables it can read. The text table names the origin as `<schema>.<table>.<field>`, or `<table>.<field>` on a database without schemas.

A table nothing points at returns an empty list.

Each row carries the origin field and its table (`id`, `name`, `display_name`, `schema`, `db_id`), the destination field, and the relationship (`Mt1`).

```sh
mb table fks <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Table id.   |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb table fks 42
mb table fks 42 --json
```

## mb table update

Update a table (display name, description, data layer, etc.).

Changes only the fields you send, all of them the table\'s own metadata: `mb field update` edits a column\'s, and nothing here changes the physical columns. `display_name`, `entity_type`, `show_in_getting_started`, `field_order` and `collection_id` don\'t take `null`: the server would keep the old value without a word, so the body check refuses it (exit 1). It refuses `data_authority: null` too, which no server takes. Refused before the request (exit 2): `visibility_type` on a server without `tableVisibilityType` (up to v65), and a medallion `data_layer` (`gold`, `silver`, `bronze`, `copper`) on a server with `tableDataLayerTiers` (v59+).

Some patch releases ignore `collection_id`, so the command checks the table the server returns. If the table didn\'t move, the rest of the update still applies, and the command reports a `partial-write` error (exit 1) that names the collection the table stayed in.

```sh
mb table update <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Table id.   |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb table update 42 --body '{"display_name":"Customers"}'
mb table update 42 --file patch.json
cat patch.json | mb table update 42
```

## mb table sync-schema

Trigger a manual schema sync for one table.

Queues an async sync of this one table and returns immediately; the server reports no completion to wait on. The sync re-reads the table\'s columns, fingerprints them, and refreshes its cached field values; it never discovers new tables, so use `mb db sync-schema <db-id>` for a table the warehouse just gained. A warehouse the server cannot connect to is refused with a 422. To sync a set of tables use `mb table bulk-sync-schema`.

Prints `{ id, status: "ok" }`.

```sh
mb table sync-schema <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Table id.   |

Examples:

```sh
mb table sync-schema 42
mb table sync-schema 42 --json
```

## mb table rescan-values

Trigger a rescan of cached field values for one table.

Queues an async rescan of the distinct values behind this table\'s filter dropdowns and returns immediately with the server\'s `success` acknowledgement. Only the sets already cached and read in the last 14 days are refreshed; a set never read, discarded, or unread for longer is skipped until a read rebuilds or revives it. To rescan a set of tables use `mb table bulk-rescan-values`.

```sh
mb table rescan-values <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Table id.   |

Examples:

```sh
mb table rescan-values 42
mb table rescan-values 42 --json
```

## mb table discard-values

Discard the cached field values of one table.

Deletes the cached distinct values behind this table\'s filter dropdowns, and with them any custom display values set on those values. No scan recreates a discarded set, neither `mb table rescan-values` nor the database\'s scheduled scan; Metabase rebuilds a set, without its display values, the next time it is read (a filter dropdown, `mb field values <id>`). Asks for confirmation on a terminal; pass \--yes to skip it, which a non-interactive run must. To discard a set of tables use `mb table bulk-discard-values`.

Returns `{ id, discarded, aborted }`.

```sh
mb table discard-values <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Table id.          |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb table discard-values 42 --yes
mb table discard-values 42
```

## mb table bulk-edit

Set the same metadata on every table a selector picks out.

The body selects tables with any of `table_ids`, `database_ids`, and `schema_ids` (each schema id is \"&lt;db-id>:&lt;schema>\", e.g. 1:public; the selectors are unioned) and sets any of `data_authority`, `data_source`, `data_layer`, `entity_type`, `owner_email`, `owner_user_id` on all of them. A body that selects no table or sets no field is refused before the request. A configured `data_authority` cannot be set back to \"unconfigured\", and `data_source` never moves to or from \"metabase-transform\". A selected table that breaks either rule fails the call, and no table is edited. `null` clears a field: `data_source`, `entity_type`, `owner_email` and `owner_user_id` read back `null`, and the next scheduled analysis sets `entity_type` again to the type it derives from the table name. A server without `tableEntityTypeEditSurvivesAnalysis` (v64+) does so over an edited `entity_type` too. `data_layer: null` reads back \"internal\" on a server with `tableDataLayerWithdrawal` (up to v65); a newer one answers it with a 400. `data_authority` takes a value, never `null`. A table stored in the \"hidden\" layer that the edit moves to another is re-synced after the call returns. On a server with `tableVisibilityType` (up to v65), a table sync hid through `visibility_type` stores another layer, usually \"internal\": the edit does not re-sync it, and sending the layer it stores leaves it hidden (`mb table update` with `visibility_type: null` shows it). The server answers the same whether or not a selector matched a table, so the output restates the accepted request and cannot say which tables were edited.

```sh
mb table bulk-edit [flags]
```

Also takes the [body](start.md#body-flags) flags.

Needs `bulkTableEdit` (v59+).

Examples:

```sh
mb table bulk-edit --body '{"table_ids":[42,43],"owner_email":"dba@example.com"}'
mb table bulk-edit --body '{"schema_ids":["1:public"],"data_layer":"final"}' --json
cat edit.json | mb table bulk-edit
```

## mb table bulk-sync-schema

Trigger a schema sync for every table a selector picks out.

Queues an async sync of every selected table and returns immediately; each sync re-reads the table\'s columns, fingerprints them, and refreshes its cached field values, and none discovers new tables (`mb db sync-schema <db-id>` does). Every database behind the selection must pass a connection test first, or the call is refused with a 422. Select with \--table-ids, \--db-ids, or \--schemas (each schema id is \"&lt;db-id>:&lt;schema>\", e.g. 1:public, and 1: selects the tables of database 1 that have no schema); the selectors are unioned. Only an admin or a data analyst may call it; anyone else gets a 403. The server answers the same whether or not a selector matched a table, so the output restates the accepted request and cannot say which tables were affected.

```sh
mb table bulk-sync-schema [flags]
```

| Flag                  | Description                                                                                                    |
| --------------------- | -------------------------------------------------------------------------------------------------------------- |
| `--table-ids <value>` | Comma-separated table ids.                                                                                     |
| `--db-ids <value>`    | Comma-separated database ids.                                                                                  |
| `--schemas <value>`   | Comma-separated schema ids, each \"&lt;db-id>:&lt;schema>\" (e.g. 1:public; 1: for the tables with no schema). |

Needs `bulkTableSync` (v59+).

Examples:

```sh
mb table bulk-sync-schema --schemas 1:public
mb table bulk-sync-schema --table-ids 42,43 --json
```

## mb table bulk-rescan-values

Trigger a rescan of cached field values for every table a selector picks out.

Queues an async rescan of the distinct values behind the filter dropdowns of every selected table and returns immediately. Only the sets already cached and read in the last 14 days are refreshed; a set never read, discarded, or unread for longer is skipped until a read rebuilds or revives it. Select with \--table-ids, \--db-ids, or \--schemas (each schema id is \"&lt;db-id>:&lt;schema>\", e.g. 1:public, and 1: selects the tables of database 1 that have no schema); the selectors are unioned. Only an admin or a data analyst may call it; anyone else gets a 403. The server answers the same whether or not a selector matched a table, so the output restates the accepted request and cannot say which tables were affected.

```sh
mb table bulk-rescan-values [flags]
```

| Flag                  | Description                                                                                                    |
| --------------------- | -------------------------------------------------------------------------------------------------------------- |
| `--table-ids <value>` | Comma-separated table ids.                                                                                     |
| `--db-ids <value>`    | Comma-separated database ids.                                                                                  |
| `--schemas <value>`   | Comma-separated schema ids, each \"&lt;db-id>:&lt;schema>\" (e.g. 1:public; 1: for the tables with no schema). |

Needs `bulkTableSync` (v59+).

Examples:

```sh
mb table bulk-rescan-values --db-ids 1
mb table bulk-rescan-values --schemas 1:public --json
```

## mb table bulk-discard-values

Discard the cached field values of every table a selector picks out.

Deletes the cached distinct values behind the filter dropdowns of every selected table, and with them any custom display values set on those values. No scan recreates a discarded set, neither `mb table bulk-rescan-values` nor the database\'s scheduled scan; Metabase rebuilds a set, without its display values, the next time it is read (a filter dropdown, `mb field values <id>`). Asks for confirmation on a terminal; pass \--yes to skip it, which a non-interactive run must. Select with \--table-ids, \--db-ids, or \--schemas (each schema id is \"&lt;db-id>:&lt;schema>\", e.g. 1:public, and 1: selects the tables of database 1 that have no schema); the selectors are unioned. Only an admin or a data analyst may call it; anyone else gets a 403. The server answers the same whether or not a selector matched a table, so the output restates the accepted request and cannot say which tables were affected.

A declined confirmation sends nothing and returns `accepted: false, aborted: true`.

```sh
mb table bulk-discard-values [flags]
```

| Flag                  | Description                                                                                                    |
| --------------------- | -------------------------------------------------------------------------------------------------------------- |
| `--table-ids <value>` | Comma-separated table ids.                                                                                     |
| `--db-ids <value>`    | Comma-separated database ids.                                                                                  |
| `--schemas <value>`   | Comma-separated schema ids, each \"&lt;db-id>:&lt;schema>\" (e.g. 1:public; 1: for the tables with no schema). |
| `--yes`               | Skip confirmation.                                                                                             |

Needs `bulkTableSync` (v59+).

Examples:

```sh
mb table bulk-discard-values --table-ids 42,43 --yes
mb table bulk-discard-values --schemas 1:staging --yes --json
```
