---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
title: "mb segment"
summary: "Manage Metabase segments."
---

# mb segment

Manage Metabase segments.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Agent skills:

- `mb skills get mbql`: the definition filter clause
- `mb skills get data-workflow`: define reusable segments

## mb segment list

List segments.

```sh
mb segment list [flags]
```

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb segment list
mb segment list --json
```

## mb segment get

Get a segment by id.

```sh
mb segment get <id> [flags]
```

| Argument | Description |
| -------- | ----------- |
| `<id>`   | Segment id. |

Examples:

```sh
mb segment get 1
mb segment get 1 --json
```

## mb segment create

Create a segment (saved filter) from JSON.

A segment is a reusable, saved row filter tied to a table. The JSON body needs `name`, `table_id`, and a `definition` (an MBQL query holding the filter). An MBQL 5 `definition` is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass.

```sh
mb segment create [flags]
```

| Flag              | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat segment.json | mb segment create
mb segment create --file segment.json
mb segment create --file segment.json --skip-validate
```

## mb segment update

Update a segment by id (body must include revision_message).

Patches only the fields you send and must include `revision_message` (recorded in the audit log). When `definition` is an MBQL 5 query it is checked against a bundled JSON Schema (print it with `mb schema query`) before sending; pass \--skip-validate to bypass.

```sh
mb segment update <id> [flags]
```

| Argument or flag  | Description                                                                                                            |
| ----------------- | ---------------------------------------------------------------------------------------------------------------------- |
| `<id>`            | Segment id.                                                                                                            |
| `--skip-validate` | Send an MBQL 5 query without the check against `mb schema query`. Use only when that schema disagrees with the server. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
cat patch.json | mb segment update 1
mb segment update 1 --file patch.json
mb segment update 1 --body '{"name":"renamed","revision_message":"rename"}'
mb segment update 1 --file patch.json --skip-validate
```

## mb segment archive

Archive (soft-delete) a segment by id.

```sh
mb segment archive <id> [flags]
```

| Argument or flag             | Description                                                                 |
| ---------------------------- | --------------------------------------------------------------------------- |
| `<id>`                       | Segment id.                                                                 |
| `--revision-message <value>` | Audit-log message recorded with the change. Default: `Archived via mb CLI`. |

Examples:

```sh
mb segment archive 1
mb segment archive 1 --revision-message "deprecated"
```
