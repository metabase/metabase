---
# Generated in https://github.com/metabase/metabase-cli. Edit it there: a change made here is lost.
generated: true
title: "mb timeline"
summary: "Manage timelines (events annotating time-series charts)."
---

# mb timeline

Manage timelines (events annotating time-series charts).

Every command on this page takes the [output](start.md#output-flags), [profile](start.md#profile-flags), and [connection](start.md#connection-flags) flags.

A time-series chart draws a timeline\'s events whose `timestamp` falls inside its range. A saved question draws the timelines its `visualization_settings` list on a server with `timelineSelectionOnSavedQuestions` (v65+), and those in its own collection on any other (a `collection_id` of `null` is the root, and sub-collections don\'t count). A dashboard card draws the timelines its card\'s `visualization_settings` list on a server with `timelineEventsOnDashboardCards` (v64+), and none on any other. To cover every case, keep the card in the timeline\'s collection and set `"timeline.selected_timeline_ids": [<timeline-id>]` in its `visualization_settings`.

## mb timeline list

List timelines.

```sh
mb timeline list [flags]
```

| Flag         | Description                                     |
| ------------ | ----------------------------------------------- |
| `--archived` | Show archived timelines instead of active ones. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb timeline list
mb timeline list --json
mb timeline list --archived --json
```

## mb timeline get

Get a timeline by id.

```sh
mb timeline get <id> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<id>`   | Timeline id. |

Examples:

```sh
mb timeline get 1
mb timeline get 1 --json
```

## mb timeline events

List events on a timeline.

```sh
mb timeline events <id> [flags]
```

| Argument or flag | Description                                    |
| ---------------- | ---------------------------------------------- |
| `<id>`           | Timeline id.                                   |
| `--archived`     | Include archived events alongside active ones. |

Also takes the [list](start.md#list-flags) flags.

Examples:

```sh
mb timeline events 1
mb timeline events 1 --archived --json
```

## mb timeline create

Create a timeline from JSON.

The JSON body needs `name`; optional fields: `description`, `icon` (star|cake|mail|warning|bell|cloud, default star), `collection_id` (null = root collection), `default`.

On a server with `timelineExtendedIcons` (v64+), `icon` also takes `mail_at`, `info`, `note` and `event`.

```sh
mb timeline create [flags]
```

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb timeline create --body '{"name":"Releases"}'
cat timeline.json | mb timeline create
mb timeline create --file timeline.json
```

## mb timeline update

Update a timeline by id.

Patches only the fields you send: `name`, `description`, `icon`, `collection_id`, `default`, `archived`. Changing `archived` cascades to every event on the timeline.

```sh
mb timeline update <id> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<id>`   | Timeline id. |

Also takes the [body](start.md#body-flags) flags.

Examples:

```sh
mb timeline update 1 --body '{"name":"Product releases"}'
cat patch.json | mb timeline update 1
mb timeline update 1 --file patch.json
```

## mb timeline archive

Archive (soft-delete) a timeline and all its events by id.

To restore the timeline and its events, run `mb timeline update <id> --body '{"archived":false}'`.

```sh
mb timeline archive <id> [flags]
```

| Argument | Description  |
| -------- | ------------ |
| `<id>`   | Timeline id. |

Examples:

```sh
mb timeline archive 1
mb timeline archive 1 --json
```

## mb timeline delete

Permanently delete a timeline and all its events by id.

You can\'t undo this. To keep the timeline restorable, use `mb timeline archive`.

```sh
mb timeline delete <id> [flags]
```

| Argument or flag | Description        |
| ---------------- | ------------------ |
| `<id>`           | Timeline id.       |
| `--yes`          | Skip confirmation. |

Examples:

```sh
mb timeline delete 1 --yes
mb timeline delete 1
```
