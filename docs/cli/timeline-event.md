---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb timeline-event"
summary: "Manage timeline events; list with `mb timeline events`."
---

# mb timeline-event

Manage timeline events; list with `mb timeline events`.

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

Events belong to a timeline, and there\'s no `mb timeline-event list`: list them with `mb timeline events <timeline-id>`. `mb timeline --help` says which charts draw them.

## mb timeline-event get

Get a timeline event by id.

```sh
mb timeline-event get <id> [flags]
```

| Argument | Description        |
| -------- | ------------------ |
| `<id>`   | Timeline event id. |

Examples:

```sh
mb timeline-event get 1
mb timeline-event get 1 --json
```

## mb timeline-event create

Create a timeline event from JSON.

The JSON body needs `name`, `timestamp` (ISO 8601), `timezone` (IANA name like UTC or America/New_York), `time_matters` (true when the time of day is significant, false when only the date is), and `timeline_id` (create the timeline first: none is created for you); optional fields: `description`, `icon` (star|cake|mail|warning|bell|cloud, default: the timeline\'s icon).

On a server with `timelineExtendedIcons` (v64+), `icon` also takes `mail_at`, `info`, `note` and `event`.

```sh
mb timeline-event create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb timeline-event create --body '{"name":"v2 launch","timestamp":"2026-07-01T00:00:00Z","timezone":"UTC","time_matters":false,"timeline_id":1}'
cat event.json | mb timeline-event create
mb timeline-event create --file event.json
```

## mb timeline-event update

Update a timeline event by id.

Patches only the fields you send: `name`, `description`, `timestamp`, `timezone`, `time_matters`, `icon`, `timeline_id` (moves the event to another timeline), `archived`.

```sh
mb timeline-event update <id> [flags]
```

| Argument | Description        |
| -------- | ------------------ |
| `<id>`   | Timeline event id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb timeline-event update 1 --body '{"name":"v2.1 launch"}'
cat patch.json | mb timeline-event update 1
mb timeline-event update 1 --file patch.json
```

## mb timeline-event archive

Archive (soft-delete) a timeline event by id.

To restore the event, run `mb timeline-event update <id> --body '{"archived":false}'`.

```sh
mb timeline-event archive <id> [flags]
```

| Argument | Description        |
| -------- | ------------------ |
| `<id>`   | Timeline event id. |

Examples:

```sh
mb timeline-event archive 1
mb timeline-event archive 1 --json
```

## mb timeline-event delete

Permanently delete a timeline event by id.

You can\'t undo this. To keep the event restorable, use `mb timeline-event archive`.

```sh
mb timeline-event delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Timeline event id. |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb timeline-event delete 1 --yes
mb timeline-event delete 1
```
